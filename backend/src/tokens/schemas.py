"""Contracts for single-source metric append credentials."""

from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator

from src.time_utils import UTCResponseDatetime
from src.v2.contract_types import ContractModel, PublicId, visible_name

Source = Literal["smart_device", "automation"]
Scope = Literal["metric_observation.append"]


class Target(ContractModel):
    device_id: PublicId
    metric_uuid: PublicId
    source_type: Source


class TokenCreate(Target):
    name: str = Field(min_length=1, max_length=100)
    expires_in_days: int = Field(ge=1, le=90)

    @field_validator("name")
    @classmethod
    def valid_name(cls, value: str) -> str:
        return visible_name(value, 100)


class TokenListResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str
    prefix: str
    revocation_id: str = Field(pattern=r"^[0-9a-f]{64}$")
    last_used_at: UTCResponseDatetime | None = None
    created_at: UTCResponseDatetime
    expires_at: UTCResponseDatetime | None = None
    active: bool = False
    scope: Scope | None = None
    device_id: PublicId | None = None
    metric_uuid: PublicId | None = None
    source_type: Source | None = None


class TokenResponse(TokenListResponse):
    token: str


class ObservationAppend(ContractModel):
    external_event_id: str = Field(min_length=1, max_length=200)
    value: str = Field(min_length=1, max_length=64, pattern=r"^-?[0-9]+(?:\.[0-9]+)?$")
    unit: str = Field(min_length=1, max_length=50)
    occurred_at: str = Field(
        max_length=40,
        pattern=r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,6})?(?:Z|[+-]\d\d:\d\d)$",
    )
    local_date: str = Field(pattern=r"^\d{4}-\d\d-\d\d$")
    timezone: str = Field(min_length=1, max_length=64)

    @field_validator("external_event_id", "unit")
    @classmethod
    def valid_text(cls, value: str) -> str:
        return visible_name(value, 200)


class ObservationReceipt(ContractModel):
    status: Literal["applied", "already_applied"]
    operation_id: UUID
    entity_uuid: UUID
