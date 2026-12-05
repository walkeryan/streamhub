"""Any signed-in client can receive: what kind of device a cast target is, and whether it asks first."""

import sqlalchemy as sa
from alembic import op

revision = "0027"
down_revision = "0026"
branch_labels = None
depends_on = None


def upgrade() -> None:
    with op.batch_alter_table("cast_target") as batch:
        batch.add_column(sa.Column("kind", sa.String(16), nullable=False, server_default="tv"))
        batch.add_column(sa.Column("auto_accept", sa.Boolean(), nullable=False, server_default=sa.false()))


def downgrade() -> None:
    with op.batch_alter_table("cast_target") as batch:
        batch.drop_column("auto_accept")
        batch.drop_column("kind")
