"""The TV's native credential: its own rotation counter on the session it belongs to."""

import sqlalchemy as sa
from alembic import op

revision = "0030"
down_revision = "0029"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("auth_session", sa.Column("native_seq", sa.Integer(), nullable=False, server_default="0"))
    op.add_column("auth_session", sa.Column("native_rotated_at", sa.DateTime()))


def downgrade() -> None:
    with op.batch_alter_table("auth_session") as batch:
        batch.drop_column("native_rotated_at")
        batch.drop_column("native_seq")
