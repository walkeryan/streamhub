"""Answer "did any rating change?" from an index instead of reading every rating's evidence."""

from alembic import op

revision = "0024"
down_revision = "0023"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_index("ix_age_classification_observed_at", "age_classification", ["observed_at"])


def downgrade() -> None:
    op.drop_index("ix_age_classification_observed_at", table_name="age_classification")
