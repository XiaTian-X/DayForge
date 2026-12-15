"""API token database models."""

from datetime import datetime
import hashlib
from typing import Optional
from sqlmodel import Field, SQLModel

from src.time_utils import utc_now


class ApiToken(SQLModel, table=True):
    """API token for programmatic access."""

    __tablename__ = "api_tokens"

    id: Optional[int] = Field(default=None, primary_key=True)
    user_id: int = Field(foreign_key="users.id", nullable=False, index=True)
    name: str = Field(max_length=100)
    # Versioned verifier (tokens.grants). Legacy bare hashes are inert.
    token_hash: str = Field(unique=True, index=True)
    prefix: str = Field(max_length=11)
    last_used_at: Optional[datetime] = Field(default=None)
    expires_at: Optional[datetime] = Field(default=None)
    created_at: datetime = Field(default_factory=utc_now)

    @property
    def revocation_id(self) -> str:
        """A public precondition for deletion, including legacy inactive rows."""
        return hashlib.sha256(
            b"DayForge/token-revocation/v1\0" + self.token_hash.encode("utf-8")
        ).hexdigest()
