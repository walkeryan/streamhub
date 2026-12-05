"""The full plot of a film or an episode (Wikipedia, else the metadata overview), cached for the recap."""

import sqlalchemy as sa
from alembic import op

revision = "0028"
down_revision = "0027"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "title_recap",
        sa.Column("key", sa.String(200), primary_key=True),
        sa.Column("paragraphs", sa.JSON(), nullable=False),
        sa.Column("source", sa.String(16), nullable=True),
        sa.Column("source_title", sa.String(512), nullable=True),
        sa.Column("source_url", sa.String(1024), nullable=True),
        sa.Column("fetched_at", sa.DateTime(), nullable=False),
        sa.Column("expires_at", sa.DateTime(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("title_recap")
