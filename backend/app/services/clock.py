from datetime import datetime, timedelta, timezone, tzinfo
from zoneinfo import ZoneInfo

from app.db.settings_repository import SettingsRepository


ZONE_KEY = "phone.zone"
BEIJING = timezone(timedelta(hours=8))


def local_zone(settings: SettingsRepository) -> tzinfo:
    """用户所在的时区，由 App 告诉服务器；服务器自己通常是 UTC。"""

    try:
        return ZoneInfo(settings.get(ZONE_KEY) or "")
    except (ValueError, OSError, KeyError):
        return BEIJING


def due_today(now: datetime, at: str, last: str, hours: int = 0) -> bool:
    """今天是不是到了 [at]（例如 08:30）还没做过；[hours] 不为 0 时，过了这么久就不补了。"""

    hour, minute = (int(part) for part in at.split(":"))
    start = now.replace(hour=hour, minute=minute, second=0, microsecond=0)
    return last != now.date().isoformat() and now >= start and (not hours or now < start + timedelta(hours=hours))
