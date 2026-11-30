"""Account preference, separate from the immutable catalog and per-device choice."""

from sqlalchemy import and_
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import aliased
from sqlmodel import col, select

from src.auth.models import User
from src.v2.appearance import IconPack
from src.v2.asset_access import asset_authority
from src.v2.asset_api_contract import (
    AssetSyncContext,
    DefaultPackState,
    DefaultPackUpdate,
    PackVersion,
)
from src.v2.asset_models import (
    AccountDefaultPack,
    AccountIconAsset,
    AccountIconBlob,
    AccountIconPack,
)
from src.v2.asset_records import asset_value, blob_ready, blob_value, pack_value
from src.v2.asset_service import MAX_SEQUENCE
from src.v2.errors import DomainError
from src.v2.invariants import require_internal


def _corrupt() -> DomainError:
    return DomainError("ASSET_METADATA_CORRUPT", "Invalid stored default icon pack")


async def _current(
    session: AsyncSession, owner: int, context: AssetSyncContext, primary: bool
) -> tuple[AccountDefaultPack | None, DefaultPackState]:
    row = await session.get(AccountDefaultPack, owner)
    selection = None
    if row is not None:
        if type(row.version) is not int or not 1 <= row.version <= MAX_SEQUENCE:
            raise _corrupt()
        if row.pack_version_id is not None:
            pack = (
                await session.execute(
                    select(AccountIconPack).where(
                        col(AccountIconPack.owner_user_id) == owner,
                        col(AccountIconPack.id) == row.pack_version_id,
                    )
                )
            ).scalar_one_or_none()
            if pack is None:
                raise _corrupt()
            value = pack_value(pack)
            selection = PackVersion(pack_id=value.pack_id, revision=value.revision)
    return row, DefaultPackState(
        context=context,
        version=row.version if row is not None else 0,
        pack=selection,
        is_primary_editor=primary,
    )


async def read_default_pack(
    session: AsyncSession, user: User, context: AssetSyncContext
) -> DefaultPackState:
    owner, primary = await asset_authority(session, user, context)
    _, state = await _current(session, owner, context, primary)
    return state


async def _require_ready(session: AsyncSession, owner: int, pack: IconPack) -> None:
    light = aliased(AccountIconBlob)
    dark = aliased(AccountIconBlob)
    members = {asset.asset_id: asset for asset in pack.assets}
    rows = (
        await session.execute(
            select(AccountIconAsset, light, dark)
            .outerjoin(
                light,
                and_(
                    col(light.owner_user_id) == owner,
                    col(light.id) == col(AccountIconAsset.light_blob_id),
                ),
            )
            .outerjoin(
                dark,
                and_(
                    col(dark.owner_user_id) == owner,
                    col(dark.id) == col(AccountIconAsset.dark_blob_id),
                ),
            )
            .where(
                col(AccountIconAsset.owner_user_id) == owner,
                col(AccountIconAsset.public_id).in_(members),
            )
        )
    ).all()
    if len(rows) != len(members):
        raise _corrupt()
    for asset, light_row, dark_row in rows:
        declared = members[asset.public_id]
        if asset_value(asset) != declared or (asset.dark_blob_id is None) != (
            declared.dark is None
        ):
            raise _corrupt()
        for expected, stored in (
            (declared.light, light_row),
            (declared.dark, dark_row),
        ):
            if stored is None:
                if expected is not None:
                    raise _corrupt()
            else:
                if expected != blob_value(stored):
                    raise _corrupt()
                if not blob_ready(stored):
                    raise DomainError("ASSET_NOT_READY", "Pack content is pending")


async def write_default_pack(
    session: AsyncSession, user: User, request: DefaultPackUpdate
) -> DefaultPackState:
    owner, primary = await asset_authority(session, user, request.context, write=True)
    if not primary:
        raise DomainError(
            "DEVICE_CAPABILITY_DENIED", "The primary editor sets the account default"
        )
    row, current = await _current(session, owner, request.context, primary)
    if current.version != request.expected_version:
        if (
            current.version == request.expected_version + 1
            and current.pack == request.pack
        ):
            return current
        raise DomainError(
            "DEFAULT_PACK_VERSION_CONFLICT", "Default pack selection has changed"
        )
    if current.version == MAX_SEQUENCE:
        raise DomainError(
            "DEFAULT_PACK_VERSION_CONFLICT", "Default pack version exhausted"
        )
    target = None
    if request.pack is not None:
        pack = (
            await session.execute(
                select(AccountIconPack).where(
                    col(AccountIconPack.owner_user_id) == owner,
                    col(AccountIconPack.pack_uuid) == request.pack.pack_id,
                    col(AccountIconPack.revision) == request.pack.revision,
                )
            )
        ).scalar_one_or_none()
        if pack is None:
            raise DomainError("PACK_NOT_FOUND", "Pack version was not found")
        await _require_ready(session, owner, pack_value(pack))
        target = require_internal(pack.id, "pack.id")

    # The authenticated reader and this write share the SQLite transaction.
    # A competing commit invalidates its snapshot and rolls the whole request back.
    version = current.version + 1
    if row is None:
        session.add(
            AccountDefaultPack(user_id=owner, version=version, pack_version_id=target)
        )
    else:
        row.pack_version_id = target
        row.version = version
    await session.flush()
    return DefaultPackState(
        context=request.context,
        version=version,
        pack=request.pack,
        is_primary_editor=True,
    )
