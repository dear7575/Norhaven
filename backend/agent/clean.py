"""把日志和错误里像密码、Token 的内容遮住，再传出这台机器。"""

import re


MASK = "***"
_NAMES = r"pass(?:word|wd|phrase)?|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|credential[s]?|cookie|session[_-]?id|密码|口令|密钥|令牌"
_RULES = (
    # 网址里的账号密码。
    (re.compile(r"(?P<keep>\b[a-z][a-z0-9+.-]*://)[^\s/@]+@", re.I), rf"\g<keep>{MASK}@"),
    (re.compile(r"(?P<keep>\b(?:authorization|proxy-authorization)\b[\"']?\s*[:=]\s*[\"']?(?:(?:bearer|basic|token)\s+)?)[^\s\"',;]+", re.I), rf"\g<keep>{MASK}"),
    (re.compile(r"(?P<keep>\b(?:bearer|basic)\s+)[a-z0-9._~+/=-]{8,}", re.I), rf"\g<keep>{MASK}"),
    # 名称可能带前缀，例如 DB_PASSWORD；带引号的值里可以有空格。
    (re.compile(rf"(?P<keep>(?:{_NAMES})[a-z0-9_]*[\"']?\s*(?:[:=：]|是|为)\s*)(?:\"[^\"]*\"|'[^']*'|[^\s,;&\"'}}\]]+)", re.I), rf"\g<keep>{MASK}"),
    (re.compile(r"\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]*"), MASK),
    (re.compile(r"\b(?:sk|pk|ghp|gho|ghs|github_pat|glpat|xox[abps])[-_][A-Za-z0-9_-]{12,}"), MASK),
    # Telegram 机器人的 Token。
    (re.compile(r"\b\d{6,12}:[A-Za-z0-9_-]{30,}"), MASK),
)
_CONTROL = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]|[\x00-\x08\x0b-\x1f\x7f]")


def clean(text: str, limit: int = 500) -> str:
    """去掉颜色代码，遮住敏感内容，再截到能显示的长度。"""

    # 先遮再截，避免截断后认不出来。
    text = _CONTROL.sub("", text)
    for pattern, shown in _RULES:
        text = pattern.sub(shown, text)
    return text if len(text) <= limit else f"{text[:limit - 1]}…"
