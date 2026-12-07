"""Store the encrypted personal model snapshot and its revision per account."""

import sqlalchemy as sa
from alembic import op

revision = "0004_personal_model_sync"
down_revision = "0003_taskbridge_capabilities"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "personal_model_sync",
        sa.Column("user_id", sa.String(36), sa.ForeignKey("users.id"), primary_key=True),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("envelope", sa.JSON(none_as_null=True), nullable=True),
        sa.Column("updated_at", sa.BigInteger(), nullable=False),
    )
