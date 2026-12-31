"""模拟一台机器上的 Docker，只有小程序用到的接口。"""

import copy
import json
import struct
from urllib.parse import unquote

import httpx


class FakeDocker:
    def __init__(self, api: str = "1.47") -> None:
        self.api = api
        self.images: dict[str, dict] = {}
        self.tags: dict[str, str] = {}
        self.remote: dict[str, str] = {}
        self.boxes: dict[str, dict] = {}
        self.calls: list[str] = []
        self.created: list[dict] = []
        # 新镜像启动后的表现：good、exit、loop、sick。
        self.behave: dict[str, str] = {}
        self.fail: set[str] = set()
        self.denied: set[str] = set()
        self.log = b""
        self.count = 0

    # ---------- 准备 ----------

    def image(self, ref: str, image_id: str, local: bool = False, **config) -> str:
        repo = ref.rsplit(":", 1)[0]
        full = f"sha256:{image_id}"
        self.images[full] = {"Id": full, "RepoDigests": [] if local else [f"{repo}@sha256:d-{image_id}"], "Config": {
            "Env": ["PATH=/bin"], "Cmd": ["run"], "Entrypoint": None, "WorkingDir": "/app", "User": "", "Labels": {}, "Volumes": None, "ExposedPorts": None, **config,
        }}
        self.tags.setdefault(ref, full)
        return full

    def publish(self, ref: str, image_id: str, **config) -> None:
        """仓库里出了新版本。"""

        self.remote[ref] = self.image(f"{ref.rsplit(':', 1)[0]}:_{image_id}", image_id, **config)

    def box(self, name: str, ref: str, running: bool = True, host: dict | None = None, networks: dict | None = None, mounts: list | None = None, **config) -> str:
        self.count += 1
        box_id, image = f"{self.count:012x}" + "f" * 52, self.images[self.tags[ref]]
        merged = {**copy.deepcopy(image["Config"]), "Image": ref, "Hostname": box_id[:12], "Tty": False}
        env = config.pop("Env", [])
        merged = {**merged, **config, "Env": env + merged["Env"], "Labels": {**(image["Config"]["Labels"] or {}), **config.get("Labels", {})}}
        self.boxes[box_id] = {
            "Id": box_id, "Name": f"/{name}", "Image": image["Id"], "RestartCount": 0, "Config": merged, "Mounts": mounts or [],
            "State": {"Status": "running" if running else "exited", "Running": running, "ExitCode": 0, "StartedAt": "2026-12-30T00:00:00Z", "FinishedAt": "0001-01-01T00:00:00Z"},
            "HostConfig": {"NetworkMode": "default", "Binds": None, "RestartPolicy": {"Name": "unless-stopped"}, "PortBindings": {}, **(host or {})},
            "NetworkSettings": {"Networks": networks if networks is not None else {"bridge": {"NetworkID": "n-bridge", "Aliases": None}}, "Ports": {}},
        }
        return box_id

    def find(self, key: str) -> dict | None:
        return next((box for box_id, box in self.boxes.items() if box_id.startswith(key) or box["Name"] == f"/{key}"), None)

    def names(self) -> dict[str, str]:
        return {box["Name"][1:]: box["State"]["Status"] for box in self.boxes.values()}

    # ---------- 接口 ----------

    @property
    def transport(self) -> httpx.MockTransport:
        return httpx.MockTransport(self.handle)

    def handle(self, request: httpx.Request) -> httpx.Response:
        path = unquote(request.url.path)
        if path == "/version":
            return httpx.Response(200, json={"ApiVersion": self.api, "MinAPIVersion": "1.24"})
        assert path.startswith(f"/v{self.api}/"), path
        parts, query = path.split("/")[2:], dict(request.url.params)
        body = json.loads(request.content) if request.content else None
        if request.method != "GET":
            self.calls.append(" ".join([request.method, parts[0], parts[-1] if len(parts) > 2 or parts[-1] == "create" else ""]).strip())
        if f"{request.method} {parts[-1]}" in self.fail:
            return httpx.Response(500, json={"message": "driver failed: password=hunter22"})
        if parts[0] == "distribution":
            ref = "/".join(parts[1:-1])
            if ref in self.denied:
                return httpx.Response(401, json={"message": "unauthorized"})
            image_id = self.remote.get(ref) or self.tags.get(ref)
            return httpx.Response(200, json={"Descriptor": {"digest": f"sha256:d-{image_id.removeprefix('sha256:')}"}})
        if parts[0] == "images":
            return self._image(request.method, parts, query)
        if parts[0] == "networks":
            self.find(body["Container"])["NetworkSettings"]["Networks"][parts[1]] = body["EndpointConfig"]
            return httpx.Response(200)
        if parts[1:] == ["json"]:
            return httpx.Response(200, json=[{"Id": box["Id"], "Names": [box["Name"]], "State": box["State"]["Status"]} for box in self.boxes.values()])
        if parts[1:] == ["create"]:
            return self._create(query["name"], body)
        box = self.find(parts[1])
        if not box:
            return httpx.Response(404, json={"message": f"No such container: {parts[1]}"})
        return self._box(request.method, box, parts[2] if len(parts) > 2 else "", query)

    def _image(self, method: str, parts: list[str], query: dict) -> httpx.Response:
        if parts[1:] == ["create"]:
            ref = f"{query['fromImage']}:{query['tag']}"
            if ref in self.denied:
                return httpx.Response(200, text='{"status":"Pulling"}\n{"errorDetail":{},"error":"unauthorized"}\n')
            if ref in self.remote:
                self.tags[ref] = self.remote[ref]
            return httpx.Response(200, text='{"status":"Pulling"}\n{"status":"Done"}\n')
        key = "/".join(parts[1:]).removesuffix("/json")
        image = self.images.get(self.tags.get(key, key))
        if not image:
            return httpx.Response(404, json={"message": "No such image"})
        if method == "DELETE":
            if any(box["Image"] == image["Id"] for box in self.boxes.values()):
                return httpx.Response(409, json={"message": "image is being used"})
            del self.images[image["Id"]]
            return httpx.Response(200, json=[])
        return httpx.Response(200, json=image)

    def _create(self, name: str, body: dict) -> httpx.Response:
        if self.find(name):
            return httpx.Response(409, json={"message": f"The container name \"/{name}\" is already in use"})
        self.created.append(copy.deepcopy(body))
        image = self.images[self.tags[body["Image"]]]
        config = {key: value for key, value in body.items() if key not in {"HostConfig", "NetworkingConfig"}}
        config["Env"] = (config.get("Env") or []) + image["Config"]["Env"]
        networks = (body.get("NetworkingConfig") or {}).get("EndpointsConfig") or {}
        box_id = self.box(name, body["Image"], False, body["HostConfig"], networks)
        config["Labels"] = {**(image["Config"]["Labels"] or {}), **(config.get("Labels") or {})}
        self.boxes[box_id]["Config"] |= config
        self.boxes[box_id]["State"]["Status"] = "created"
        return httpx.Response(201, json={"Id": box_id})

    def _box(self, method: str, box: dict, action: str, query: dict) -> httpx.Response:
        state = box["State"]
        if method == "DELETE":
            assert query["v"] == "false", "不能删数据卷"
            del self.boxes[box["Id"]]
        elif action == "json":
            return httpx.Response(200, json=box)
        elif action == "stats":
            self.count += 1
            return httpx.Response(200, json={
                "cpu_stats": {"cpu_usage": {"total_usage": self.count * 100}, "system_cpu_usage": self.count * 10_000},
                "memory_stats": {"usage": 300, "stats": {"inactive_file": 100}},
            })
        elif action == "logs":
            return httpx.Response(200, content=self.log)
        elif action == "rename":
            if self.find(query["name"]):
                return httpx.Response(409, json={"message": "name is already in use"})
            box["Name"] = f"/{query['name']}"
        elif action == "stop":
            state |= {"Status": "exited", "Running": False, "ExitCode": 143}
        else:
            how = self.behave.get(box["Image"], "good")
            state |= {"Status": "running", "Running": True}
            if how == "exit":
                state |= {"Status": "exited", "Running": False, "ExitCode": 3}
            elif how == "loop":
                box["RestartCount"] = 2
            elif how == "sick":
                state["Health"] = {"Status": "unhealthy"}
        return httpx.Response(204)


def frame(kind: int, text: str) -> bytes:
    """没有终端的容器，日志每块前面有来源和长度。"""

    content = text.encode()
    return struct.pack(">BxxxL", kind, len(content)) + content
