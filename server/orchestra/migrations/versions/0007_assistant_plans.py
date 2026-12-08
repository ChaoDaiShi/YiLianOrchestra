"""Store user-approved assistant tool plans and their step evidence."""

import sqlalchemy as sa
from alembic import op

revision = "0007_assistant_plans"
down_revision = "0006_fabric_provenance"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "assistant_plans",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("user_id", sa.String(36), sa.ForeignKey("users.id"), nullable=False),
        sa.Column("revision", sa.Integer(), nullable=False),
        sa.Column("payload", sa.JSON(), nullable=False),
        sa.Column("created_at", sa.BigInteger(), nullable=False),
    )
    op.create_index("ix_assistant_plans_user_id", "assistant_plans", ["user_id"])
