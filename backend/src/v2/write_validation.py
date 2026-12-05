"""Contracts for new writes. Historical DTOs and replay hashes stay unchanged."""

from __future__ import annotations

from decimal import Decimal, DecimalException
import json
import math
from typing import Any

from fastapi import HTTPException

from src.v2.errors import DomainError
from src.v2.schemas import (
    ActivityEventPayload,
    ActivityMetricLinkPayload,
    ApiModel,
    MetricCore,
    MetricObservationPayload,
    PlanNodeCore,
)


def _check_number(literal: str) -> None:
    # Starlette's cached JSON and the existing operation fingerprint both use
    # Python float. Detect aliases against original bytes before either can grant
    # replay or create an ambiguous receipt. Never re-encode a stored operation.
    number = float(literal)
    if not math.isfinite(number) or Decimal(str(number)) != Decimal(literal):
        raise ValueError("ambiguous number")


def _check_text(value: Any) -> None:
    # Escaped isolated UTF-16 surrogates survive Python JSON decoding but cannot
    # be stored as UTF-8. Objects are visited bottom-up by object_pairs_hook.
    if isinstance(value, str):
        value.encode("utf-8")
    elif isinstance(value, list):
        for item in value:
            _check_text(item)


def _check_object(pairs: list[tuple[str, Any]]) -> None:
    if len(dict(pairs)) != len(pairs):
        raise ValueError("duplicate member")
    for key, value in pairs:
        _check_text(key)
        _check_text(value)


def require_unambiguous_json(raw: bytes) -> None:
    try:
        json.loads(
            raw,
            parse_float=_check_number,
            parse_constant=_check_number,
            object_pairs_hook=_check_object,
        )
    except (ValueError, DecimalException, RecursionError) as exc:
        raise HTTPException(422, detail={"code": "INVALID_SYNC_INPUT"}) from exc


def valid_metric_number(value: Decimal) -> bool:
    """NUMERIC(20,6), Android decimal -> Double -> decimal, SQLite -> ORM.

    Android compares the shortest decimal, while SQLAlchemy formats the
    underlying binary64 to six places when decoding a SQLite Numeric column.
    The two comparisons are independent for large fractional values.
    """
    if not value.is_finite() or value.copy_abs() >= Decimal("1e14"):
        return False
    number = float(value)
    return Decimal(str(number)) == value and Decimal(format(number, ".6f")) == value


def valid_contract_text(value: str) -> bool:
    # Match Kotlin isNotBlank + no ISO control. Field-specific limits are
    # enforced in the DTO by Unicode code points, without trimming identities.
    return bool(value.strip()) and all(
        ord(c) >= 32 and not 127 <= ord(c) <= 159 for c in value
    )


def require_portable_zone(zone: str) -> None:
    # Already checked against ZoneInfo by the input DTO. Exclude host files,
    # leap-second trees and known nonportable aliases before publishing new facts.
    # Never translate their dates or reinterpret old receipts on replay.
    if zone.startswith(("posix/", "right/")) or zone in {
        "localtime",
        "posixrules",
        "Factory",
        "EST",
        "MST",
        "HST",
        "GMT+0",
        "GMT-0",
    }:
        raise DomainError("INVALID_PAYLOAD", "Use a portable IANA region or UTC")


def validate_new_payload(model: ApiModel) -> None:
    """Apply after authorization and exact replay, before merge and on its result."""
    numbers: tuple[Decimal | None, ...] = ()
    labels: tuple[str, ...] = ()
    if isinstance(model, PlanNodeCore):
        labels = (model.title,)
        if model.activity is not None:
            require_portable_zone(model.activity.timezone)
        if model.activity is not None and model.activity.tracking_mode == "check":
            target = model.activity.target_value
            if target > 2_147_483_647 or target != target.to_integral_value():
                raise DomainError("INVALID_PAYLOAD", "Check target must fit an integer")
    elif isinstance(model, MetricCore):
        labels = (model.name, model.unit)
        numbers = (model.target_value, model.target_value_upper)
    elif isinstance(model, MetricObservationPayload):
        labels = (model.unit,)
        numbers = (model.value,)
    elif isinstance(model, ActivityMetricLinkPayload):
        numbers = (model.coefficient,)
    if isinstance(model, (MetricObservationPayload, ActivityEventPayload)):
        require_portable_zone(model.timezone)
        if model.source_type in {"smart_device", "automation"}:
            labels += (model.external_event_id or "",)
    if not all(valid_contract_text(label) for label in labels):
        raise DomainError("INVALID_PAYLOAD", "Invalid name, unit or external event ID")
    if any(n is not None and not valid_metric_number(n) for n in numbers):
        raise DomainError("INVALID_PAYLOAD", "Metric number cannot be stored exactly")
