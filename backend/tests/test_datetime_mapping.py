"""SQLite stores UTC instants without an offset; API normalization stays explicit."""

from datetime import UTC, datetime

from sqlalchemy import DateTime, MetaData, literal, select
from sqlmodel import SQLModel

from src.time_utils import as_utc


async def test_mapped_timestamps_preserve_migrated_sqlite_utc_values(runtime_engine):
    schema = MetaData()
    async with runtime_engine.connect() as connection:
        await connection.run_sync(schema.reflect)
        timestamps = [
            column
            for table in schema.tables.values()
            for column in table.columns
            if isinstance(column.type, DateTime)
        ]
        assert timestamps
        mappings = []
        for stored in timestamps:
            mapped = SQLModel.metadata.tables[stored.table.name].c[stored.name]
            assert isinstance(mapped.type, DateTime), str(mapped)
            assert mapped.type.timezone is False, str(mapped)
            assert mapped.nullable == stored.nullable, str(mapped)
            mappings.append(mapped.type)

        # Exercise both bind and result processing with the actual column types.
        instant = datetime(2026, 11, 1, 1, 30, 0, 123456, tzinfo=UTC)
        stored_utc = instant.replace(tzinfo=None)
        for value in (instant, stored_utc):
            statement = select(*(literal(value, type_=kind) for kind in mappings))
            row = (await connection.execute(statement)).one()
            assert tuple(row) == (stored_utc,) * len(mappings)
            assert all(as_utc(timestamp) == instant for timestamp in row)
