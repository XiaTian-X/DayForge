"""Tests for environment variable configuration loading."""

import re
import warnings

import pytest
from pydantic import ValidationError

from src.config import Settings, DEFAULT_JWT_SECRET


DEFAULT_SECRET_WARNING = (
    "WARNING: Using default JWT_SECRET_KEY. This is allowed for local development only."
)
# Deliberately synthetic: enough bytes for HMAC tests, not a deployment secret.
EXPLICIT_TEST_SECRET = "test" * 8


pytestmark = pytest.mark.usefixtures("isolated_settings_env")


def test_settings_loads_defaults(monkeypatch):
    """Settings loads defaults without inherited environment or a local .env."""
    monkeypatch.delenv("JWT_SECRET_KEY")
    with pytest.warns(
        UserWarning, match=f"^{re.escape(DEFAULT_SECRET_WARNING)}$"
    ) as captured:
        settings = Settings()

    assert len(captured) == 1
    assert settings.JWT_SECRET_KEY == DEFAULT_JWT_SECRET
    assert settings.DATABASE_TYPE == "sqlite"
    assert settings.SQLITE_DB_PATH == "./dev.db"
    assert settings.JWT_ALGORITHM == "HS256"
    assert settings.ACCESS_TOKEN_EXPIRE_MINUTES == 30
    assert settings.REFRESH_TOKEN_EXPIRE_DAYS == 30
    assert "http://localhost:3000" in settings.CORS_ORIGINS


def test_settings_override_with_env(monkeypatch):
    monkeypatch.setenv("JWT_SECRET_KEY", EXPLICIT_TEST_SECRET)
    monkeypatch.setenv("DATABASE_TYPE", "sqlite")
    monkeypatch.setenv("SQLITE_DB_PATH", "./custom-env.db")
    monkeypatch.setenv("CORS_ORIGINS", '["https://example.com"]')

    settings = Settings()

    assert settings.JWT_SECRET_KEY == EXPLICIT_TEST_SECRET
    assert settings.DATABASE_TYPE == "sqlite"
    assert settings.SQLITE_DB_PATH == "./custom-env.db"
    assert settings.CORS_ORIGINS == ["https://example.com"]


@pytest.mark.parametrize(
    ("field", "units_per_day"),
    [("ACCESS_TOKEN_EXPIRE_MINUTES", 1440), ("REFRESH_TOKEN_EXPIRE_DAYS", 1)],
)
@pytest.mark.parametrize("days", [0, -1, 4_000_000, 10**18])
def test_invalid_jwt_expiration_is_rejected_at_config_load(
    monkeypatch, field, units_per_day, days
):
    # Four million days fits timedelta, but goes beyond datetime's last year.
    monkeypatch.setenv(field, str(days * units_per_day))
    with pytest.raises(ValidationError) as failure:
        Settings(ENVIRONMENT="production", JWT_SECRET_KEY=EXPLICIT_TEST_SECRET)
    assert [error["loc"] for error in failure.value.errors()] == [(field,)]
    assert EXPLICIT_TEST_SECRET not in str(failure.value)


@pytest.mark.parametrize(("minutes", "days"), [(5, 1), (3_000_000_000, 1_000_000)])
def test_representable_jwt_expirations_are_used_for_new_tokens(
    monkeypatch, minutes, days
):
    from datetime import UTC, datetime
    from src.auth import service

    monkeypatch.setenv("ACCESS_TOKEN_EXPIRE_MINUTES", str(minutes))
    monkeypatch.setenv("REFRESH_TOKEN_EXPIRE_DAYS", str(days))
    config = Settings(ENVIRONMENT="production", JWT_SECRET_KEY=EXPLICIT_TEST_SECRET)
    monkeypatch.setattr(service, "settings", config)
    start = int(datetime.now(UTC).timestamp())
    access = service.verify_token(service.create_access_token({}))
    refresh = service.verify_token(service.create_refresh_token({}))
    end = int(datetime.now(UTC).timestamp())
    assert access is not None
    assert refresh is not None
    assert start <= access["exp"] - minutes * 60 <= end
    assert start <= refresh["exp"] - days * 86_400 <= end


def test_settings_dotenv_is_opt_in_for_isolated_tests(monkeypatch, tmp_path):
    """Ignore ambient .env files while still exercising explicit dotenv loading."""
    dotenv = tmp_path / ".env"
    dotenv.write_text(
        f"JWT_SECRET_KEY={EXPLICIT_TEST_SECRET}\nSQLITE_DB_PATH=./dotenv-test.db\n",
        encoding="utf-8",
    )
    monkeypatch.chdir(tmp_path)
    assert Settings().SQLITE_DB_PATH == "./dev.db"

    monkeypatch.delenv("JWT_SECRET_KEY")
    monkeypatch.setitem(Settings.model_config, "env_file", dotenv)
    with warnings.catch_warnings(record=True) as captured:
        warnings.simplefilter("always")
        settings = Settings()

    assert not captured
    assert settings.JWT_SECRET_KEY == EXPLICIT_TEST_SECRET
    assert settings.SQLITE_DB_PATH == "./dotenv-test.db"


@pytest.mark.parametrize("environment", ["development", "Development"])
@pytest.mark.parametrize("explicit_default", [False, True])
def test_jwt_secret_key_warning(monkeypatch, environment, explicit_default):
    """Missing and explicitly configured development defaults both warn once."""
    monkeypatch.setenv("ENVIRONMENT", environment)
    if explicit_default:
        monkeypatch.setenv("JWT_SECRET_KEY", DEFAULT_JWT_SECRET)
    else:
        monkeypatch.delenv("JWT_SECRET_KEY")

    with pytest.warns(
        UserWarning, match=f"^{re.escape(DEFAULT_SECRET_WARNING)}$"
    ) as captured:
        settings = Settings()

    assert len(captured) == 1
    assert settings.JWT_SECRET_KEY == DEFAULT_JWT_SECRET


@pytest.mark.parametrize("environment", ["development", "production", "Production"])
def test_explicit_jwt_secret_does_not_warn(monkeypatch, environment):
    monkeypatch.setenv("ENVIRONMENT", environment)
    monkeypatch.setenv("JWT_SECRET_KEY", EXPLICIT_TEST_SECRET)
    with warnings.catch_warnings(record=True) as captured:
        warnings.simplefilter("always")
        settings = Settings()

    assert not captured
    assert settings.JWT_SECRET_KEY == EXPLICIT_TEST_SECRET


def test_cors_origins_default():
    settings = Settings()

    assert len(settings.CORS_ORIGINS) > 0
    assert any("localhost" in origin for origin in settings.CORS_ORIGINS)
    assert "http://localhost:3000" in settings.CORS_ORIGINS


@pytest.mark.parametrize("environment", ["production", "Production"])
@pytest.mark.parametrize("explicit_default", [False, True])
def test_production_rejects_default_jwt_secret(
    monkeypatch, environment, explicit_default
):
    monkeypatch.setenv("ENVIRONMENT", environment)
    if explicit_default:
        monkeypatch.setenv("JWT_SECRET_KEY", DEFAULT_JWT_SECRET)
    else:
        monkeypatch.delenv("JWT_SECRET_KEY")
    with pytest.raises(ValidationError, match="JWT_SECRET_KEY"):
        Settings()


def test_admin_credentials_must_be_complete_and_strong():
    with pytest.raises(ValidationError, match="configured together"):
        Settings(ADMIN_USERNAME="admin", ADMIN_PASSWORD=None)
    with pytest.raises(ValidationError, match="at least 12"):
        Settings(ADMIN_USERNAME="admin", ADMIN_PASSWORD="short")


def test_production_accepts_explicit_security_configuration():
    settings = Settings(
        ENVIRONMENT="production",
        JWT_SECRET_KEY=EXPLICIT_TEST_SECRET,
        ADMIN_USERNAME="dayforge-admin",
        ADMIN_PASSWORD="a-strong-admin-password",
    )
    assert settings.ENVIRONMENT == "production"


@pytest.mark.parametrize(
    ("algorithm", "key"),
    [
        ("HS256", "x"),
        ("HS256", "   " + DEFAULT_JWT_SECRET + "   "),
        ("HS256", " " * 32),
        ("HS256", "replace-with-at-least-32-random-bytes"),
        ("HS384", "a" * 47),
        ("HS512", "a" * 63),
        ("none", "a" * 64),
    ],
)
def test_production_rejects_weak_or_unsupported_signing_settings(algorithm, key):
    with pytest.raises(ValidationError) as failure:
        Settings(ENVIRONMENT="production", JWT_ALGORITHM=algorithm, JWT_SECRET_KEY=key)
    assert "input_value=" not in str(failure.value)


@pytest.mark.parametrize(
    "environment", ["prod", "prodution", "staging", "", " development! "]
)
def test_only_development_can_use_weak_secrets(environment):
    for key in (DEFAULT_JWT_SECRET, "short"):
        with pytest.raises(ValidationError, match="JWT_SECRET_KEY"):
            Settings(ENVIRONMENT=environment, JWT_SECRET_KEY=key)
    assert (
        Settings(
            ENVIRONMENT=environment, JWT_SECRET_KEY=EXPLICIT_TEST_SECRET
        ).JWT_SECRET_KEY
        == EXPLICIT_TEST_SECRET
    )
