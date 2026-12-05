"""Background media analysis: scrub previews and intro/credits detection made by the hub."""

import sqlalchemy as sa
from alembic import op

revision = "0026"
down_revision = "0025"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "media_analysis",
        sa.Column("id", sa.Integer(), primary_key=True, autoincrement=True),
        sa.Column("source_id", sa.String(32), sa.ForeignKey("source.id", ondelete="CASCADE"), nullable=False),
        sa.Column("ext_id", sa.String(128), nullable=False),
        sa.Column("kind", sa.String(16), nullable=False),
        sa.Column("state", sa.String(16), nullable=False),
        sa.Column("priority", sa.Integer(), nullable=False),
        sa.Column("attempts", sa.Integer(), nullable=False),
        sa.Column("season_key", sa.String(160), nullable=True),
        sa.Column("data", sa.JSON(), nullable=False),
        sa.Column("error", sa.String(64), nullable=True),
        sa.Column("requested_at", sa.DateTime(), nullable=False),
        sa.Column("updated_at", sa.DateTime(), nullable=False),
        sa.Column("next_try_at", sa.DateTime(), nullable=True),
        sa.UniqueConstraint("source_id", "ext_id", "kind", name="uq_media_analysis"),
    )
    op.create_index("ix_media_analysis_queue", "media_analysis", ["state", "priority"])
    op.create_index("ix_media_analysis_season", "media_analysis", ["source_id", "season_key"])


def downgrade() -> None:
    op.drop_index("ix_media_analysis_season", table_name="media_analysis")
    op.drop_index("ix_media_analysis_queue", table_name="media_analysis")
    op.drop_table("media_analysis")
