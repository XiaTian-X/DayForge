"""Keep the household membership invariant on every role removal path."""

from fastapi import HTTPException
from sqlalchemy.ext.asyncio import AsyncSession
from sqlmodel import col, select

from src.v2.models import HouseholdMembership


async def require_replacement_owner(
    session: AsyncSession, member: HouseholdMembership
) -> None:
    """Check and change memberships in one request transaction.

    Membership status is distinct from account access. Emergency account
    disablement must remain possible even for the only household owner.
    """
    if member.role != "owner" or member.status != "active":
        return
    other = await session.execute(
        select(HouseholdMembership.id)
        .where(
            HouseholdMembership.household_id == member.household_id,
            HouseholdMembership.role == "owner",
            HouseholdMembership.status == "active",
            col(HouseholdMembership.deleted_at).is_(None),
            HouseholdMembership.id != member.id,
        )
        .limit(1)
    )
    if other.first() is None:
        raise HTTPException(
            status_code=409, detail="A household must keep an active owner"
        )
