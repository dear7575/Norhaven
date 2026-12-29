import pytest
from sqlalchemy import text

from app.core.config import get_settings
from app.core.credentials import CredentialKeyError, encrypt_credential
from app.db.credential_migration import prepare_stored_credentials
from app.db.hub_repository import HubRepository
from app.db.settings_repository import SettingsRepository, create_settings_engine


KEY = "unit-test-encryption-key"
SECRETS = ("service-secret", "bot-secret")


@pytest.fixture
def set_key(monkeypatch):
    def apply(value: str) -> None:
        monkeypatch.setenv("CREDENTIAL_ENCRYPTION_KEY", value)
        get_settings.cache_clear()

    yield apply
    monkeypatch.undo()
    get_settings.cache_clear()


def build(tmp_path):
    engine = create_settings_engine(f"sqlite:///{tmp_path / 'secrets.db'}")
    return engine, SettingsRepository(engine), HubRepository(engine)


def seed(settings, hub) -> tuple[str, str]:
    settings.set("telegram.botToken", "bot-secret")
    settings.set("telegram.chatId", "12345")
    return hub.add_service("npm", "NPM", "http://npm:81", "service-secret"), hub.add_source("脚本")


def assert_readable(settings, hub, service_id, source_id) -> None:
    assert settings.get("telegram.botToken") == "bot-secret"
    assert settings.get("telegram.chatId") == "12345"
    assert hub.service(service_id)["secret"] == "service-secret"
    assert hub.source_by_token(hub.source(source_id)["token"])["id"] == source_id


def database_bytes(engine, tmp_path) -> bytes:
    engine.dispose()
    return (tmp_path / "secrets.db").read_bytes()


def test_without_key_storage_stays_plaintext(tmp_path, set_key) -> None:
    set_key("")
    engine, *repositories = build(tmp_path)
    ids = seed(*repositories)

    assert prepare_stored_credentials(engine) == 0
    assert_readable(*repositories, *ids)
    with engine.connect() as connection:
        assert connection.execute(text("SELECT secret FROM hub_services")).scalar() == "service-secret"


def test_existing_plaintext_is_migrated_once_and_removed_from_file(tmp_path, set_key) -> None:
    set_key("")
    engine, *repositories = build(tmp_path)
    ids = seed(*repositories)
    set_key(KEY)

    assert prepare_stored_credentials(engine) == 3
    assert prepare_stored_credentials(engine) == 0
    assert_readable(*repositories, *ids)
    content = database_bytes(engine, tmp_path)
    assert not [secret for secret in SECRETS if secret.encode() in content]


def test_new_credentials_are_written_encrypted(tmp_path, set_key) -> None:
    set_key(KEY)
    engine, *repositories = build(tmp_path)
    ids = seed(*repositories)

    assert_readable(*repositories, *ids)
    content = database_bytes(engine, tmp_path)
    assert not [secret for secret in SECRETS if secret.encode() in content]


@pytest.mark.parametrize("wrong_key", ["", "another-encryption-key"])
def test_missing_or_wrong_key_is_reported_at_startup(tmp_path, set_key, wrong_key) -> None:
    set_key(KEY)
    engine, *repositories = build(tmp_path)
    seed(*repositories)
    set_key(wrong_key)

    with pytest.raises(CredentialKeyError, match="CREDENTIAL_ENCRYPTION_KEY"):
        prepare_stored_credentials(engine)


def test_short_key_is_rejected(set_key) -> None:
    set_key("short")

    with pytest.raises(CredentialKeyError, match="16"):
        encrypt_credential("secret")
