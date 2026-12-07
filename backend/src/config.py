"""Configuration management for the backend application."""

import warnings
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Optional
from pydantic import PositiveInt, ValidationInfo, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict
from functools import lru_cache

from src.storage.database_adapter import DatabaseAdapter, build_database_adapter


# Default JWT secret for development - should be overridden in production
DEFAULT_JWT_SECRET = "your-secret-key-change-in-production"


class Settings(BaseSettings):
    """Application settings loaded from environment variables.

    Attributes:
        DATABASE_TYPE: Supported database type (currently only 'sqlite')
        DATABASE_URL: Full SQLite async URL (optional, overrides SQLITE_DB_PATH)
        SQLITE_DB_PATH: Path to SQLite database file
        JWT_SECRET_KEY: Secret key for JWT encoding/decoding
        JWT_ALGORITHM: Algorithm for JWT encoding (default: HS256)
        ACCESS_TOKEN_EXPIRE_MINUTES: Access token expiration in minutes
        REFRESH_TOKEN_EXPIRE_DAYS: Refresh token expiration in days
        CORS_ORIGINS: List of allowed CORS origins
    """

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        case_sensitive=False,
        extra="ignore",
        hide_input_in_errors=True,
    )

    # Database settings
    DATABASE_TYPE: str = "sqlite"
    DATABASE_URL: Optional[str] = None
    SQLITE_DB_PATH: str = "./dev.db"
    # Formal startup requires an initialized private root and an off-volume identity.
    ASSET_ROOT: Path | None = None
    DAYFORGE_EXPECTED_INSTANCE_ID: str | None = None
    DAYFORGE_EXPECTED_SYNC_EPOCH: str | None = None

    # JWT settings
    JWT_SECRET_KEY: str = DEFAULT_JWT_SECRET
    JWT_ALGORITHM: str = "HS256"
    ACCESS_TOKEN_EXPIRE_MINUTES: PositiveInt = 30
    REFRESH_TOKEN_EXPIRE_DAYS: PositiveInt = 30

    # Runtime environment and optional explicit admin bootstrap.
    ENVIRONMENT: str = "development"
    ADMIN_USERNAME: Optional[str] = None
    ADMIN_PASSWORD: Optional[str] = None

    # CORS settings
    CORS_ORIGINS: list[str] = [
        "http://localhost:3000",
        "http://localhost:5173",
        "http://localhost:8080",
        "http://localhost:4200",
    ]

    @field_validator("ACCESS_TOKEN_EXPIRE_MINUTES", "REFRESH_TOKEN_EXPIRE_DAYS")
    @classmethod
    def require_representable_expiry(cls, value: int, info: ValidationInfo) -> int:
        unit = (
            timedelta(minutes=1)
            if info.field_name == "ACCESS_TOKEN_EXPIRE_MINUTES"
            else timedelta(days=1)
        )
        remaining = datetime.max.replace(tzinfo=UTC) - datetime.now(UTC)
        if value > remaining // unit:
            raise ValueError("Token expiration exceeds the UTC datetime range")
        return value

    @model_validator(mode="after")
    def validate_runtime_settings(self):
        """Fail closed for unsupported storage and unsafe production secrets."""
        build_database_adapter(
            self.DATABASE_TYPE, self.DATABASE_URL, self.SQLITE_DB_PATH
        )
        development = self.ENVIRONMENT.strip().lower() == "development"
        if self.ASSET_ROOT is not None and (
            not self.ASSET_ROOT.is_absolute()
            or self.ASSET_ROOT == Path("/")
            or ".." in self.ASSET_ROOT.parts
        ):
            raise ValueError("ASSET_ROOT must be a non-root absolute directory")
        if bool(self.ADMIN_USERNAME) != bool(self.ADMIN_PASSWORD):
            raise ValueError(
                "ADMIN_USERNAME and ADMIN_PASSWORD must be configured together"
            )
        if self.ADMIN_PASSWORD and len(self.ADMIN_PASSWORD) < 12:
            raise ValueError("ADMIN_PASSWORD must contain at least 12 characters")
        if not development and self.JWT_SECRET_KEY.strip() == DEFAULT_JWT_SECRET:
            raise ValueError(
                "JWT_SECRET_KEY must be explicitly configured in production"
            )
        if not development:
            minimum = {"HS256": 32, "HS384": 48, "HS512": 64}.get(self.JWT_ALGORITHM)
            if minimum is None:
                raise ValueError("Unsupported production JWT_ALGORITHM")
            key = self.JWT_SECRET_KEY.strip()
            if (
                key == "replace-with-at-least-32-random-bytes"
                or len(key.encode()) < minimum
            ):
                raise ValueError(
                    f"JWT_SECRET_KEY requires at least {minimum} random bytes in production"
                )
        if self.JWT_SECRET_KEY == DEFAULT_JWT_SECRET and development:
            warnings.warn(
                "WARNING: Using default JWT_SECRET_KEY. "
                "This is allowed for local development only.",
                UserWarning,
            )
        return self


@lru_cache()
def get_settings() -> Settings:
    """Get cached settings instance (singleton pattern).

    Returns:
        Settings instance with application configuration.
    """
    return Settings()


def get_database_adapter() -> DatabaseAdapter:
    """Return a validated adapter for the configured supported backend."""
    settings = get_settings()
    return build_database_adapter(
        settings.DATABASE_TYPE,
        settings.DATABASE_URL,
        settings.SQLITE_DB_PATH,
    )


def get_database_url() -> str:
    """Return the validated async application URL."""
    return get_database_adapter().async_url


def get_migration_database_url() -> str:
    """Return the validated synchronous URL used by Alembic and maintenance tools."""
    return get_database_adapter().migration_url


# Convenience singleton instance
settings = get_settings()


__all__ = [
    "Settings",
    "settings",
    "get_settings",
    "get_database_adapter",
    "get_database_url",
    "get_migration_database_url",
    "DEFAULT_JWT_SECRET",
]
