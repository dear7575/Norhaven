import base64
import json
import logging
import os
import threading
import time
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from typing import Any
from urllib.parse import urlsplit

import httpx
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from app.db.push_repository import PushRepository, push_repository
from app.db.settings_repository import SettingsRepository, settings_repository
from app.services.network_settings import NetworkSettingsService


logger = logging.getLogger(__name__)
PRIVATE_KEY_SETTING = "push.vapidPrivateKey"
# 协议要求提供联系地址；使用通用占位值，不向推送服务透露部署者信息。
VAPID_SUBJECT = "mailto:admin@example.com"
VAPID_LIFETIME_SECONDS = 12 * 3600
# 手机离线时，推送服务最多代为保留一天。
MESSAGE_TTL_SECONDS = 24 * 3600
RECORD_SIZE = 4096
GONE_STATUSES = {404, 410}


class PushTemporaryError(RuntimeError):
    """网络或推送服务暂时异常，可以稍后重试。"""


def b64url_encode(value: bytes) -> str:
    """编码为不带填充的 base64url。"""

    return base64.urlsafe_b64encode(value).rstrip(b"=").decode()


def b64url_decode(value: str) -> bytes:
    """解码可省略填充的 base64url。"""

    return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


def _public_bytes(key: ec.EllipticCurvePrivateKey) -> bytes:
    return key.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint
    )


def _hkdf(secret: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=length, salt=salt, info=info).derive(secret)


def load_device_key(p256dh: str) -> ec.EllipticCurvePublicKey:
    """解析手机提供的公钥。"""

    return ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), b64url_decode(p256dh))


def encrypt_payload(
    payload: bytes,
    p256dh: str,
    auth: str,
    salt: bytes | None = None,
    server_key: ec.EllipticCurvePrivateKey | None = None,
) -> bytes:
    """按 RFC 8291（aes128gcm）加密，只有目标设备能解开；后两个参数仅用于核对标准样例。"""

    salt = salt or os.urandom(16)
    server_key = server_key or ec.generate_private_key(ec.SECP256R1())
    server_public = _public_bytes(server_key)
    shared_secret = server_key.exchange(ec.ECDH(), load_device_key(p256dh))
    key_info = b"WebPush: info\x00" + b64url_decode(p256dh) + server_public
    input_key = _hkdf(shared_secret, b64url_decode(auth), key_info, 32)
    content_key = _hkdf(input_key, salt, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = _hkdf(input_key, salt, b"Content-Encoding: nonce\x00", 12)
    # 末尾的 0x02 表示这是最后一段内容。
    encrypted = AESGCM(content_key).encrypt(nonce, payload + b"\x02", None)
    header = salt + RECORD_SIZE.to_bytes(4, "big") + bytes([len(server_public)]) + server_public
    return header + encrypted


def vapid_authorization(endpoint: str, key: ec.EllipticCurvePrivateKey, now: float | None = None, lifetime: int = VAPID_LIFETIME_SECONDS) -> str:
    """生成证明推送来自本服务的 VAPID 请求头。"""

    target = urlsplit(endpoint)
    claims = {
        "aud": f"{target.scheme}://{target.netloc}",
        "exp": int(now if now is not None else time.time()) + lifetime,
        "sub": VAPID_SUBJECT,
    }
    unsigned = ".".join(
        b64url_encode(json.dumps(part, separators=(",", ":")).encode())
        for part in ({"typ": "JWT", "alg": "ES256"}, claims)
    )
    r, s = decode_dss_signature(key.sign(unsigned.encode(), ec.ECDSA(hashes.SHA256())))
    signature = b64url_encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
    return f"vapid t={unsigned}.{signature}, k={b64url_encode(_public_bytes(key))}"


class WebPushService:
    """向已开启推送的设备发送系统通知。"""

    # 推送服务暂时不可用时的重试间隔；仍失败则放弃，通知仍然能在 App 里看到。
    RETRY_DELAYS = (5, 30, 120, 600)

    def __init__(
        self,
        repository: PushRepository = push_repository,
        settings_repository_value: SettingsRepository = settings_repository,
        client_factory: Callable[..., httpx.Client] = httpx.Client,
    ) -> None:
        """初始化推送服务。"""

        self.repository = repository
        self.settings_repository = settings_repository_value
        self.network_settings = NetworkSettingsService(settings_repository_value)
        self.client_factory = client_factory
        self.lock = threading.Lock()
        self.executor: ThreadPoolExecutor | None = None
        self.stop_event = threading.Event()

    def start(self) -> None:
        """允许发送和重试。"""

        self.stop_event.clear()

    def shutdown(self) -> None:
        """停止发送，未完成的重试不再执行。"""

        self.stop_event.set()
        with self.lock:
            executor, self.executor = self.executor, None
        if executor:
            executor.shutdown(wait=False, cancel_futures=True)

    def _private_key(self) -> ec.EllipticCurvePrivateKey:
        """读取本服务的签名密钥，首次使用时生成。"""

        with self.lock:
            stored = self.settings_repository.get(PRIVATE_KEY_SETTING)
            if stored:
                return ec.derive_private_key(int.from_bytes(b64url_decode(stored), "big"), ec.SECP256R1())
            key = ec.generate_private_key(ec.SECP256R1())
            raw = key.private_numbers().private_value.to_bytes(32, "big")
            self.settings_repository.set(PRIVATE_KEY_SETTING, b64url_encode(raw))
            logger.info("已生成系统推送密钥")
            return key

    def public_key(self) -> str:
        """返回手机申请推送地址时使用的公钥。"""

        return b64url_encode(_public_bytes(self._private_key()))

    def prepare(self, device: dict[str, Any], payload: dict[str, Any], lifetime: int) -> tuple[str, str, bytes]:
        """提前加密并签名一条推送，返回地址、签名和内容；拿到它的机器看不到内容，也发不了别的内容。"""

        body = encrypt_payload(json.dumps(payload, ensure_ascii=False).encode(), device["p256dh"], device["auth"])
        return device["endpoint"], vapid_authorization(device["endpoint"], self._private_key(), lifetime=lifetime), body

    def devices(self) -> list[dict[str, Any]]:
        """列出已开启推送的设备，不包含推送地址和密钥。"""

        return [
            {
                "id": device["id"],
                "label": device["label"],
                "createdAt": device["created_at"],
                "lastSentAt": device["last_sent_at"],
            }
            for device in self.repository.list()
        ]

    def send(self, device: dict[str, Any], payload: dict[str, Any]) -> bool:
        """向单个设备发送通知；设备已退订时移除登记并返回 False。

        异常:
            PushTemporaryError: 网络或推送服务暂时异常。
            RuntimeError: 推送服务拒绝了请求。
        """

        endpoint = device["endpoint"]
        host = urlsplit(endpoint).netloc
        network_settings = self.network_settings.get()
        body = encrypt_payload(json.dumps(payload, ensure_ascii=False).encode(), device["p256dh"], device["auth"])
        headers = {
            "authorization": vapid_authorization(endpoint, self._private_key()),
            "content-encoding": "aes128gcm",
            "content-type": "application/octet-stream",
            "ttl": str(MESSAGE_TTL_SECONDS),
            # 高优先级可在手机息屏省电时及时送达。
            "urgency": "high",
        }
        try:
            with self.client_factory(
                timeout=network_settings.timeout_ms / 1000,
                proxy=network_settings.proxy_url or None,
            ) as client:
                response = client.request("POST", endpoint, headers=headers, content=body)
        except httpx.HTTPError as exc:
            raise PushTemporaryError(
                f"服务器连不上推送服务 {host}，请检查系统设置里的代理地址（{type(exc).__name__}）"
            ) from exc
        if response.status_code in GONE_STATUSES:
            self.repository.delete(device["id"])
            logger.info("设备已退订系统推送，已移除：device=%s", device["id"])
            return False
        if response.status_code == 429 or response.status_code >= 500:
            raise PushTemporaryError(f"推送服务 {host} 暂时不可用：HTTP {response.status_code}")
        if not response.is_success:
            raise RuntimeError(f"推送服务 {host} 拒绝了通知：HTTP {response.status_code}")
        self.repository.mark_sent(device["id"])
        return True

    def send_test(self, device_id: str) -> None:
        """立即向指定设备发送测试通知。"""

        device = self.repository.get(device_id)
        if not device:
            raise ValueError("这台设备尚未开启通知")
        delivered = self.send(device, {
            "title": "Norhaven 通知正常",
            "body": "以后有新消息，会像这样提醒你。",
        })
        if not delivered:
            raise ValueError("这台设备的推送已失效，请重新开启通知")

    def broadcast(self, payload: dict[str, Any], label: str) -> None:
        """在后台把内容推送到全部设备，不阻塞调用方；label 只用于日志。"""

        for device in self.repository.list():
            self._submit(device, payload, 0, label)

    def _submit(self, device: dict[str, Any], payload: dict[str, Any], attempt: int, label: str) -> None:
        with self.lock:
            if self.stop_event.is_set():
                return
            if self.executor is None:
                self.executor = ThreadPoolExecutor(max_workers=4, thread_name_prefix="web-push")
            self.executor.submit(self._deliver, device, payload, attempt, label)

    def _deliver(self, device: dict[str, Any], payload: dict[str, Any], attempt: int, label: str) -> None:
        try:
            # 重试期间设备可能已关闭通知。
            if attempt and not self.repository.get(device["id"]):
                return
            if self.send(device, payload):
                logger.info("系统推送已发送：%s device=%s", label, device["id"])
        except PushTemporaryError as exc:
            if attempt >= len(self.RETRY_DELAYS):
                logger.error("系统推送多次失败，已放弃：%s error=%s", label, exc)
                return
            delay = self.RETRY_DELAYS[attempt]
            logger.warning("系统推送失败，%s 秒后重试：%s error=%s", delay, label, exc)
            timer = threading.Timer(delay, self._submit, (device, payload, attempt + 1, label))
            timer.daemon = True
            timer.start()
        except Exception as exc:
            logger.error("系统推送失败：%s error=%s", label, exc)


web_push_service = WebPushService()
