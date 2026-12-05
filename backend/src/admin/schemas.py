"""Pydantic schemas for admin endpoints."""

from pydantic import BaseModel, ConfigDict, Field, StrictBool
from typing import Literal, Optional
from uuid import UUID

from src.time_utils import UTCResponseDatetime


class AdminInput(BaseModel):
    model_config = ConfigDict(extra="forbid")


class AdminUserCreate(AdminInput):
    """Create a local account managed by an administrator."""

    username: str = Field(min_length=3, max_length=32, pattern=r"^[a-zA-Z0-9_]+$")
    password: str = Field(min_length=8, max_length=128)
    is_admin: StrictBool = False


class UserStatusUpdate(AdminInput):
    """Request schema for updating user status."""

    is_active: StrictBool


class AdminPasswordReset(AdminInput):
    """Request schema for admin password reset."""

    new_password: str = Field(min_length=8, max_length=128)


class AdminUserResponse(BaseModel):
    """Admin user response schema with all fields."""

    id: int
    public_id: UUID
    username: str
    email: Optional[str] = None
    phone: Optional[str] = None
    is_active: bool
    is_verified: bool
    is_admin: bool
    status: str
    created_at: UTCResponseDatetime
    updated_at: UTCResponseDatetime

    model_config = ConfigDict(from_attributes=True)


class AdminHouseholdCreate(AdminInput):
    name: str = Field(min_length=1, max_length=100)


class AdminHouseholdUpdate(AdminInput):
    name: Optional[str] = Field(default=None, min_length=1, max_length=100)
    is_active: Optional[StrictBool] = None


class AdminHouseholdMemberUpsert(AdminInput):
    user_id: UUID
    role: Literal["owner", "admin", "member"] = "member"


class AdminHouseholdMemberResponse(BaseModel):
    membership_id: UUID
    user_id: UUID
    username: str
    role: str
    status: str
    joined_at: Optional[UTCResponseDatetime] = None


class AdminHouseholdResponse(BaseModel):
    household_id: UUID
    name: str
    is_active: bool
    revision: int
    created_by_user_id: UUID
    members: list[AdminHouseholdMemberResponse] = Field(default_factory=list)


class AdminDeviceProvision(AdminInput):
    installation_id: str = Field(min_length=8, max_length=100)
    platform: Literal["desktop", "hardware", "service"]
    device_class: Literal["hardware", "automation"]
    display_name: Optional[str] = Field(default=None, max_length=100)


class AdminDeviceEditingUpdate(AdminInput):
    structural_edit_enabled: StrictBool


__all__ = [
    "UserStatusUpdate",
    "AdminUserCreate",
    "AdminPasswordReset",
    "AdminUserResponse",
    "AdminHouseholdCreate",
    "AdminHouseholdUpdate",
    "AdminHouseholdMemberUpsert",
    "AdminHouseholdMemberResponse",
    "AdminHouseholdResponse",
    "AdminDeviceProvision",
    "AdminDeviceEditingUpdate",
]
