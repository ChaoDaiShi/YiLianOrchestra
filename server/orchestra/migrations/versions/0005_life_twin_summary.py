"""Store separately authorized encrypted Life Twin summaries."""

import sqlalchemy as sa
from alembic import op

revision = "0005_life_twin_summary"
down_revision = "0004_personal_model_sync"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "life_twin_summary_sync",
        sa.Column("user_id", sa.String(36), sa.ForeignKey("users.id"), primary_key=True),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("envelope", sa.JSON(none_as_null=True), nullable=True),
        sa.Column("updated_at", sa.BigInteger(), nullable=False),
    )


def downgrade():
    op.drop_table("life_twin_summary_sync")
