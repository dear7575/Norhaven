"""连接大模型的接口，支持 OpenAI 兼容和 Anthropic 两种；回答边生成边返回。"""

import base64
import json
import re
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlsplit

import httpx

from agent.clean import MASK, clean
from app.services.outside import TIMEOUT_SECONDS, Outside, ServiceError


# 会思考的模型可能很久才写出第一个字。
ANSWER_SECONDS = 300
# Anthropic 的接口必须写上限；够写完一次回答，也包括它思考用的。
MAX_TOKENS = 16_000
MAX_STREAM_BYTES = 32 * 1024 * 1024
# 列表里不能聊天的模型。
OTHER_MODELS = re.compile(r"embed|whisper|tts|dall-e|moderation|rerank|transcribe", re.I)
_THINK = re.compile(r"\s*<think>", re.I)
_CJK = re.compile(r"[\u2e80-\u9fff\uac00-\ud7af\uff00-\uffef]")
IMAGE_TOKENS = 1_200


def estimate(text: str) -> int:
    """接口没有给出用量时，按字数估算 token。"""

    wide = len(_CJK.findall(text))
    return round(wide * 0.8 + (len(text) - wide) / 3.6)


@dataclass(frozen=True)
class Attached:
    """随问题发出去的图片或 PDF；其他文件已经转成文字。"""

    kind: str
    name: str
    media: str
    content: bytes

    @property
    def data(self) -> str:
        """编码后的内容。"""

        return base64.b64encode(self.content).decode()


@dataclass
class Call:
    """模型要用的一个工具；[args] 为 None 表示写的内容不完整。"""

    id: str
    name: str
    args: dict[str, Any] | None


@dataclass
class Reply:
    """一次回答。[raw] 是接口原来的内容，接着用工具时要原样带回去。"""

    text: str = ""
    calls: list[Call] = field(default_factory=list)
    tokens_in: int = 0
    tokens_out: int = 0
    counted: bool = False
    cut: bool = False
    refused: bool = False
    stopped: bool = False
    raw: Any = None


def user(text: str, files: list[Attached] | None = None) -> dict[str, Any]:
    """用户说的一句话，可以带图片和 PDF。"""

    return {"role": "user", "text": text, "files": files or []}


def said(text: str) -> dict[str, Any]:
    """模型以前的回答。"""

    return {"role": "assistant", "text": text}


def results(reply: Reply, found: list[tuple[Call, str]]) -> list[dict[str, Any]]:
    """模型用了工具以后，要接着发给它的内容。"""

    return [{"role": "raw", "raw": reply.raw}, {"role": "tools", "found": found}]


class _Shown:
    """去掉有的模型写在回答前面的思考过程，只留下回答。"""

    def __init__(self, on_text: Callable[[str], None]) -> None:
        self.on_text = on_text
        self.waiting = ""
        self.state = "start"
        self.text = ""

    def add(self, text: str) -> None:
        """收到一段。"""

        if self.state == "text":
            return self._show(text)
        self.waiting += text
        if self.state == "start":
            lead = self.waiting.lstrip()
            if _THINK.match(self.waiting):
                self.state = "think"
            elif len(lead) >= 7 or not "<think>".startswith(lead.lower()):
                self.state, held, self.waiting = "text", self.waiting, ""
                return self._show(held)
        if self.state == "think" and "</think>" in self.waiting:
            self.state, held, self.waiting = "text", self.waiting.split("</think>", 1)[1].lstrip(), ""
            self._show(held)
        return None

    def end(self) -> str:
        """收完了，返回全部回答。"""

        if self.state == "start" and self.waiting:
            self._show(self.waiting)
            self.waiting = ""
        return self.text.strip()

    def _show(self, text: str) -> None:
        if text:
            self.text += text
            self.on_text(text)


class ModelClient(Outside):
    """连接大模型的接口。"""

    label = "模型接口"
    # 不认识“返回用量”这个选项的接口。
    without_usage: set[str] = set()

    def __init__(self, style: str, base_url: str, key: str, client_factory: Callable[..., httpx.Client] = httpx.Client) -> None:
        """初始化；密钥只放在请求头里。"""

        super().__init__(base_url, client_factory=client_factory)
        self.style = style
        self.key = key

    def _headers(self) -> dict[str, str]:
        if self.style == "anthropic":
            # 这个版本的接口一直可用，兼容它的第三方接口也都认识。
            return {"x-api-key": self.key, "anthropic-version": "2023-06-01"} if self.key else {"anthropic-version": "2023-06-01"}
        return {"authorization": f"Bearer {self.key}"} if self.key else {}

    def _reason(self, response: httpx.Response) -> str:
        try:
            error = response.json().get("error")
            told = str(error.get("message") if isinstance(error, dict) else error or "")
        except (ValueError, AttributeError):
            told = ""
        # 有的接口会在错误里带上密钥。
        told = clean(told.replace(self.key, MASK) if self.key else told, 200)
        code = response.status_code
        known = {401: "密钥不正确", 403: "这个密钥没有权限", 404: "没有这个模型，或者地址不对", 402: "余额不足", 413: "内容太多，请少带一些", 429: "请求太频繁，或者额度用完了", 529: "模型现在太忙，请稍后再试"}
        shown = known.get(code) or ("模型接口出错" if code >= 500 else "模型接口拒绝了这次请求")
        return f"{shown}（{code}）" + (f"：{told}" if told else "")

    def models(self) -> list[str]:
        """能用的模型名称。"""

        response = self.http("GET", "/models", headers=self._headers(), params={"limit": "1000"} if self.style == "anthropic" else None)
        if response.status_code >= 400:
            raise ServiceError(self._reason(response))
        body = self.parse(response)
        found = body.get("data") if isinstance(body, dict) else None
        if not isinstance(found, list):
            raise ServiceError("这个接口没有给出模型列表")
        names = {str(item.get("id") or "") for item in found if isinstance(item, dict)}
        return sorted(name for name in names if name and not OTHER_MODELS.search(name))

    # ---------- 提问 ----------

    def ask(self, model: str, system: str, messages: list[dict[str, Any]], tools: list[dict[str, Any]] | None = None, last: bool = False,
            on_text: Callable[[str], None] = lambda _text: None, stopped: Callable[[], bool] = lambda: False) -> Reply:
        """问一次。[on_text] 每收到一段文字就调用；[last] 表示不要再用工具；[stopped] 为真时不再接收，已经收到的照样返回。"""

        body = self._anthropic(model, system, messages, tools, last) if self.style == "anthropic" else self._openai(model, system, messages, tools, last)
        shown, reply = _Shown(on_text), Reply()
        try:
            self._receive(body, shown, reply, stopped)
        except _Refused as exc:
            hint = self._hint(exc.response, messages, tools)
            raise ServiceError(f"{self._reason(exc.response)}{hint}") from exc
        reply.text = shown.end()
        if not reply.counted:
            reply.tokens_in = estimate(json.dumps([system, tools or [], *[{**one, "files": []} if one["role"] == "user" else str(one) for one in messages]], ensure_ascii=False))
            reply.tokens_in += sum(IMAGE_TOKENS if one.kind == "image" else max(1500, len(one.content) // 40) for item in messages for one in item.get("files") or [])
            reply.tokens_out = estimate(reply.text) + sum(estimate(str(call.args)) for call in reply.calls)
        return reply

    @staticmethod
    def _hint(response: httpx.Response, messages: list[dict[str, Any]], tools: list[dict[str, Any]] | None) -> str:
        """这类错误多半是模型不支持，说清楚该怎么办。"""

        if response.status_code not in {400, 404, 415, 422, 500, 501}:
            return ""
        kinds = {one.kind for item in messages for one in item.get("files") or []}
        if kinds:
            what = "、".join(name for kind, name in (("image", "图片"), ("pdf", "PDF")) if kind in kinds)
            return f"。这个模型可能不能看{what}，换一个试试"
        return "。这个模型可能不支持工具调用，换一个试试" if tools and response.status_code != 404 else ""

    def _receive(self, body: dict[str, Any], shown: _Shown, reply: Reply, stopped: Callable[[], bool]) -> None:
        path = "/messages" if self.style == "anthropic" else "/chat/completions"
        origin = urlsplit(self.base_url).netloc
        if self.style != "anthropic" and origin not in self.without_usage:
            body = {**body, "stream_options": {"include_usage": True}}
        try:
            with self._open(path, body) as response:
                self._read(response, shown, reply, stopped)
        except _Refused as exc:
            if "stream_options" in body and exc.response.status_code in {400, 422} and re.search("stream_options|include_usage", exc.response.text):
                self.without_usage.add(origin)
                return self._receive({key: value for key, value in body.items() if key != "stream_options"}, shown, reply, stopped)
            raise
        return None

    @contextmanager
    def _open(self, path: str, body: dict[str, Any]) -> Iterator[httpx.Response]:
        try:
            with (
                self.client_factory(timeout=httpx.Timeout(ANSWER_SECONDS, connect=TIMEOUT_SECONDS), follow_redirects=False, trust_env=False) as client,
                client.stream("POST", f"{self.base_url}{path}", headers=self._headers(), json=body) as response,
            ):
                if response.is_redirect:
                    raise ServiceError("这个地址会跳转到别处，请填写跳转后的地址")
                if response.status_code >= 400:
                    raise _Refused(httpx.Response(response.status_code, content=response.read()))
                yield response
        except httpx.TimeoutException as exc:
            raise ServiceError(f"{self.label} 响应超时") from exc
        except httpx.ConnectError as exc:
            raise ServiceError(f"连不上 {self.label}，请检查地址") from exc
        except (httpx.HTTPError, httpx.InvalidURL) as exc:
            raise ServiceError(f"和 {self.label} 的连接断开了，请重试") from exc

    def _read(self, response: httpx.Response, shown: _Shown, reply: Reply, stopped: Callable[[], bool]) -> None:
        reader = _Anthropic(shown, reply) if self.style == "anthropic" else _OpenAi(shown, reply)
        if "json" in response.headers.get("content-type", ""):
            # 有的接口不支持边生成边返回，一次给全部。
            found = self._json(response.read())
            reader.whole(found)
            return
        size, rest, known = 0, b"", False
        for chunk in response.iter_bytes():
            if stopped():
                reply.stopped = True
                return
            size += len(chunk)
            if size > MAX_STREAM_BYTES:
                raise ServiceError("回答太长了")
            # 只按换行分，内容里可能有别的分行符号。
            *lines, rest = (rest + chunk).split(b"\n")
            for line in lines:
                line = line.strip()
                if not line.startswith(b"data:") or (data := line[5:].strip()) == b"[DONE]":
                    continue
                known = True
                self._check(found := self._json(data))
                reader.event(found)
        if not known:
            raise ServiceError(f"这个地址返回的不是 {self.label} 的内容")
        reader.end()

    def _json(self, content: bytes) -> dict[str, Any]:
        try:
            found = json.loads(content)
        except ValueError as exc:
            raise ServiceError(f"这个地址返回的不是 {self.label} 的内容") from exc
        if not isinstance(found, dict):
            raise ServiceError(f"这个地址返回的不是 {self.label} 的内容")
        self._check(found)
        return found

    def _check(self, found: dict[str, Any]) -> None:
        """回答到一半也可能出错。"""

        if found.get("type") == "error" or found.get("error"):
            error = found.get("error")
            busy = isinstance(error, dict) and error.get("type") == "overloaded_error"
            raise ServiceError(self._reason(httpx.Response(529 if busy else 500, json={"error": error})))

    # ---------- 两种接口的写法 ----------

    @staticmethod
    def _openai(model: str, system: str, messages: list[dict[str, Any]], tools: list[dict[str, Any]] | None, last: bool) -> dict[str, Any]:
        shown: list[dict[str, Any]] = [{"role": "system", "content": system}] if system else []
        for one in messages:
            if one["role"] == "raw":
                shown.append(one["raw"])
            elif one["role"] == "tools":
                shown += [{"role": "tool", "tool_call_id": call.id, "content": text} for call, text in one["found"]]
            elif one.get("files"):
                parts = [
                    {"type": "image_url", "image_url": {"url": f"data:{file.media};base64,{file.data}"}} if file.kind == "image"
                    else {"type": "file", "file": {"filename": file.name, "file_data": f"data:{file.media};base64,{file.data}"}} for file in one["files"]
                ]
                shown.append({"role": "user", "content": [*parts, {"type": "text", "text": one["text"]}]})
            else:
                shown.append({"role": one["role"], "content": one["text"]})
        # 不写长度上限：新旧模型用的名称不一样，写错会直接失败。
        body: dict[str, Any] = {"model": model, "messages": shown, "stream": True}
        if tools:
            body["tools"] = [{"type": "function", "function": {"name": tool["name"], "description": tool["description"], "parameters": tool["schema"]}} for tool in tools]
            if last:
                body["tool_choice"] = "none"
        return body

    @staticmethod
    def _anthropic(model: str, system: str, messages: list[dict[str, Any]], tools: list[dict[str, Any]] | None, last: bool) -> dict[str, Any]:
        keep = {"cache_control": {"type": "ephemeral"}}
        shown: list[dict[str, Any]] = []
        for one in messages:
            if one["role"] == "raw":
                shown.append(one["raw"])
            elif one["role"] == "tools":
                shown.append({"role": "user", "content": [{"type": "tool_result", "tool_use_id": call.id, "content": text} for call, text in one["found"]]})
            else:
                parts: list[dict[str, Any]] = [
                    {"type": "image" if file.kind == "image" else "document", "source": {"type": "base64", "media_type": file.media, "data": file.data}} for file in one.get("files") or []
                ]
                shown.append({"role": one["role"], "content": [*parts, {"type": "text", "text": one["text"]}]})
        # 前面没有变的内容不用每次重新算，能便宜不少。
        if shown and isinstance(shown[-1]["content"], list):
            *before, end = shown[-1]["content"]
            shown[-1] = {**shown[-1], "content": [*before, {**end, **keep}]}
        body: dict[str, Any] = {"model": model, "max_tokens": MAX_TOKENS, "messages": shown, "stream": True}
        if system:
            body["system"] = [{"type": "text", "text": system, **keep}]
        if tools:
            body["tools"] = [{"name": tool["name"], "description": tool["description"], "input_schema": tool["schema"]} for tool in tools]
            if last:
                body["tool_choice"] = {"type": "none"}
        return body


class _Refused(Exception):
    """接口返回了错误。"""

    def __init__(self, response: httpx.Response) -> None:
        super().__init__(response.status_code)
        self.response = response


def _arguments(text: str) -> dict[str, Any] | None:
    try:
        found = json.loads(text or "{}")
    except ValueError:
        return None
    return found if isinstance(found, dict) else None


def _number(value: Any) -> int:
    return value if isinstance(value, int) and value > 0 else 0


class _OpenAi:
    """读取 OpenAI 兼容接口的回答。"""

    def __init__(self, shown: _Shown, reply: Reply) -> None:
        self.shown = shown
        self.reply = reply
        self.calls: list[dict[str, Any]] = []
        self.places: dict[Any, dict[str, Any]] = {}
        self.thinking = ""
        self.content = ""

    def event(self, found: dict[str, Any]) -> None:
        """收到一段。"""

        self._usage(found.get("usage"))
        for choice in (found.get("choices") or [])[:1]:
            self._part(choice.get("delta") or {})
            self._finish(choice.get("finish_reason"))

    def whole(self, found: dict[str, Any]) -> None:
        """一次收到全部。"""

        self._usage(found.get("usage"))
        choice = (found.get("choices") or [{}])[0]
        self._part(choice.get("message") or {})
        self._finish(choice.get("finish_reason"))
        self.end()

    def _usage(self, usage: Any) -> None:
        if isinstance(usage, dict) and _number(usage.get("prompt_tokens")):
            self.reply.tokens_in, self.reply.tokens_out, self.reply.counted = _number(usage.get("prompt_tokens")), _number(usage.get("completion_tokens")), True

    def _finish(self, reason: Any) -> None:
        self.reply.cut |= reason == "length"
        self.reply.refused |= reason == "content_filter"

    def _part(self, delta: dict[str, Any]) -> None:
        if isinstance(text := delta.get("content"), str):
            self.content += text
            self.shown.add(text)
        self.thinking += str(delta.get("reasoning_content") or "")
        for piece in delta.get("tool_calls") or []:
            place = piece.get("index", piece.get("id"))
            known = self.places.get(place)
            # 有的接口不给序号，编号变了就是新的一个。
            if known is None or (piece.get("id") and known["id"] and piece["id"] != known["id"]):
                known = {"id": "", "type": "function", "function": {"name": "", "arguments": ""}}
                self.places[place] = known
                self.calls.append(known)
            # 有的接口会带上自己要用的内容，接着问时要原样带回。
            known |= {key: value for key, value in piece.items() if key not in {"index", "function"} and value}
            function = piece.get("function") or {}
            known["function"]["name"] = known["function"]["name"] or function.get("name") or ""
            arguments = function.get("arguments") or ""
            known["function"]["arguments"] += arguments if isinstance(arguments, str) else json.dumps(arguments, ensure_ascii=False)

    def end(self) -> None:
        """收完了，整理要用的工具。"""

        for index, call in enumerate(self.calls):
            call["id"] = call["id"] or f"call_{index}"
            args = _arguments(call["function"]["arguments"])
            if args is None:
                call["function"]["arguments"] = "{}"
            self.reply.calls.append(Call(call["id"], call["function"]["name"], args))
        self.reply.raw = {"role": "assistant", "content": self.content or None, **({"tool_calls": self.calls} if self.calls else {}),
                          **({"reasoning_content": self.thinking} if self.thinking and self.calls else {})}


class _Anthropic:
    """读取 Anthropic 接口的回答；思考的部分要原样带回去。"""

    def __init__(self, shown: _Shown, reply: Reply) -> None:
        self.shown = shown
        self.reply = reply
        self.blocks: dict[int, dict[str, Any]] = {}
        self.inputs: dict[int, str] = {}
        self.usage: dict[str, Any] = {}

    def event(self, found: dict[str, Any]) -> None:
        """收到一段。"""

        kind = found.get("type")
        if kind == "message_start":
            self._count((found.get("message") or {}).get("usage"))
        elif kind == "content_block_start":
            block = dict(found.get("content_block") or {})
            self.blocks[found.get("index", len(self.blocks))] = block
            if block.get("type") == "text":
                self.shown.add(str(block.get("text") or ""))
        elif kind == "content_block_delta":
            self._delta(found.get("index", 0), found.get("delta") or {})
        elif kind == "message_delta":
            self._count(found.get("usage"))
            self._stop((found.get("delta") or {}).get("stop_reason"))

    def _delta(self, index: int, delta: dict[str, Any]) -> None:
        block = self.blocks.setdefault(index, {"type": "text", "text": ""})
        kind = delta.get("type")
        if kind == "text_delta":
            block["text"] = str(block.get("text") or "") + str(delta.get("text") or "")
            self.shown.add(str(delta.get("text") or ""))
        elif kind == "thinking_delta":
            block["thinking"] = str(block.get("thinking") or "") + str(delta.get("thinking") or "")
        elif kind == "signature_delta":
            block["signature"] = str(delta.get("signature") or "")
        elif kind == "input_json_delta":
            self.inputs[index] = self.inputs.get(index, "") + str(delta.get("partial_json") or "")

    def _count(self, usage: Any) -> None:
        if isinstance(usage, dict):
            self.usage |= {key: value for key, value in usage.items() if isinstance(value, int)}

    def _stop(self, reason: Any) -> None:
        self.reply.cut |= reason == "max_tokens"
        self.reply.refused |= reason == "refusal"

    def whole(self, found: dict[str, Any]) -> None:
        """一次收到全部。"""

        self._count(found.get("usage"))
        self._stop(found.get("stop_reason"))
        for index, block in enumerate(found.get("content") or []):
            self.blocks[index] = dict(block)
            if block.get("type") == "text":
                self.shown.add(str(block.get("text") or ""))
        self.end()

    def end(self) -> None:
        """收完了，整理要用的工具和用量。"""

        content = []
        for index, block in sorted(self.blocks.items()):
            if block.get("type") == "tool_use":
                args = _arguments(self.inputs[index]) if self.inputs.get(index) else block.get("input") if isinstance(block.get("input"), dict) else {}
                block["input"] = args or {}
                self.reply.calls.append(Call(str(block.get("id") or ""), str(block.get("name") or ""), args))
            # 空的文字带回去会被拒绝。
            if block.get("type") != "text" or block.get("text"):
                content.append(block)
        self.reply.raw = {"role": "assistant", "content": content}
        total = sum(self.usage.get(key, 0) for key in ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens"))
        if total:
            self.reply.tokens_in, self.reply.tokens_out, self.reply.counted = total, self.usage.get("output_tokens", 0), True
