"""Add the last capability report to each Windows device."""

import sqlalchemy as sa
from alembic import op

revision = "0003_taskbridge_capabilities"
down_revision = "0002_product_accounts"
branch_labels = None
depends_on = None


def upgrade():
    op.add_column("taskbridge_devices", sa.Column("capabilities", sa.JSON(), nullable=True))
