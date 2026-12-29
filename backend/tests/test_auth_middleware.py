import importlib

from fastapi.testclient import TestClient

from app.main import app


def reset_network_service(tmp_path, monkeypatch):
    database_url = f"sqlite:///{tmp_path / 'auth.db'}"
    monkeypatch.setenv("DATABASE_URL", database_url)
    import app.core.config as config_module
    import app.db.settings_repository as repository_module
    import app.services.network_settings as service_module
    import app.api.system as system_module

    config_module.get_settings.cache_clear()
    importlib.reload(repository_module)
    importlib.reload(service_module)
    system_module.network_settings_service = service_module.network_settings_service


def test_api_requires_admin_password() -> None:
    client = TestClient(app)

    response = client.get("/api/system/network-settings")

    assert response.status_code == 401
    assert response.json() == {"error": "unauthorized"}


def test_password_is_only_accepted_in_the_header(tmp_path, monkeypatch) -> None:
    reset_network_service(tmp_path, monkeypatch)
    client = TestClient(app)

    # 网址会留在各种日志里，不能带密码。
    assert client.get("/api/system/network-settings?token=admin%40123456").status_code == 401
    assert client.get("/api/system/network-settings", headers={"x-admin-password": "admin@123456"}).status_code == 200


def test_server_introduces_itself_only_after_login(test_client) -> None:
    assert test_client.get("/api/server").json()["name"] == "Norhaven"
    assert TestClient(app).get("/api/server").status_code == 401


def test_interface_is_not_listed() -> None:
    client = TestClient(app)
    assert [client.get(path).status_code for path in ("/docs", "/redoc", "/openapi.json")] == [404, 404, 404]


def test_health_does_not_require_admin_password() -> None:
    client = TestClient(app)

    response = client.get("/health")

    assert response.status_code == 200
