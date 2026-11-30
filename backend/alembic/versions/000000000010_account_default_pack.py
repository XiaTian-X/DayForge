"""Account-wide default icon pack; existing devices retain their local choices."""

from alembic import context, op
import sqlalchemy as sa

revision = "000000000010"
down_revision = "000000000009"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "account_default_packs",
        sa.Column("user_id", sa.Integer(), sa.ForeignKey("users.id"), primary_key=True),
        sa.Column("version", sa.BigInteger(), nullable=False),
        sa.Column("pack_version_id", sa.Integer(), nullable=True),
        sa.ForeignKeyConstraint(
            ["user_id", "pack_version_id"],
            ["account_icon_packs.owner_user_id", "account_icon_packs.id"],
            name="fk_default_pack_owner_version",
        ),
        sa.CheckConstraint(
            "version >= 1 AND version <= 9223372036854775807",
            name="ck_default_pack_version",
        ),
    )


def downgrade() -> None:
    if context.is_offline_mode():
        raise RuntimeError("Account default pack downgrade requires online validation")
    if (
        op.get_bind()
        .execute(sa.text("SELECT 1 FROM account_default_packs LIMIT 1"))
        .first()
    ):
        raise RuntimeError("Account default pack selections must not be discarded")
    op.drop_table("account_default_packs")
