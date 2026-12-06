"""Local editorial store and command line for the public knowledge library."""

import argparse
import json
import sqlite3
from contextlib import closing, contextmanager
from datetime import date, datetime, timezone
from os import environ
from pathlib import Path
from typing import Literal

from pydantic import ValidationError

from .lifeatlas_models import KnowledgeSeed, KnowledgeVersion, SOURCE_CHECK_REASON


class ReviewError(ValueError):
    pass


def library_path() -> Path:
    default = Path(__file__).resolve().parent.parent / 'lifeatlas.sqlite3'
    return Path(environ.get('LIFEATLAS_LIBRARY_DB', default))


def version(row: sqlite3.Row) -> KnowledgeVersion:
    return KnowledgeVersion.model_validate(dict(row))


class KnowledgeRegistry:
    def __init__(self, path: Path, *, baselines: tuple[KnowledgeSeed, ...] = ()):
        self.path = path
        self.baselines = {claim.id: claim for claim in baselines if claim.risk == 'low'}

    @contextmanager
    def connection(self, *, write=False):
        if write:
            self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(sqlite3.connect(self.path)) as db, db:
            db.row_factory = sqlite3.Row
            if write:
                db.execute('''CREATE TABLE IF NOT EXISTS revisions (
                    id TEXT NOT NULL,
                    revision INTEGER NOT NULL,
                    content TEXT NOT NULL,
                    status TEXT NOT NULL,
                    reviewer TEXT,
                    reviewed_at TEXT,
                    change_reason TEXT NOT NULL,
                    PRIMARY KEY (id, revision)
                )''')
                db.execute('BEGIN IMMEDIATE')
            yield db

    def register_baseline(self, db, id):
        baseline = self.baselines.get(id)
        if baseline:
            db.execute('''INSERT OR IGNORE INTO revisions (id, revision, content, status, change_reason)
                VALUES (?, ?, ?, 'published', ?)''',
                (id, baseline.revision, baseline.model_dump_json(), SOURCE_CHECK_REASON))

    def add(self, claim: KnowledgeSeed, change_reason: str):
        if not change_reason.strip():
            raise ReviewError('请登记新版本的修订原因。')
        with self.connection(write=True) as db:
            self.register_baseline(db, claim.id)
            previous = db.execute('SELECT max(revision) FROM revisions WHERE id = ?', (claim.id,)).fetchone()[0]
            if previous is not None and claim.revision <= previous:
                raise ReviewError(f'版本号必须大于现有版本 {previous}。')
            db.execute('''INSERT INTO revisions (id, revision, content, status, change_reason)
                VALUES (?, ?, ?, 'draft', ?)''',
                (claim.id, claim.revision, claim.model_dump_json(), change_reason.strip()))

    @staticmethod
    def require(db, id, revision, status):
        row = db.execute('SELECT * FROM revisions WHERE id = ? AND revision = ?', (id, revision)).fetchone()
        if row is None or row['status'] != status:
            raise ReviewError(f'{id} 的第 {revision} 版需要处于 {status} 状态。')
        return row

    def submit(self, id: str, revision: int):
        with self.connection(write=True) as db:
            self.require(db, id, revision, 'draft')
            db.execute("UPDATE revisions SET status = 'in_review' WHERE id = ? AND revision = ?", (id, revision))

    def approve(self, id: str, revision: int, *, reviewer: str, change_reason: str):
        if not reviewer.strip() or not change_reason.strip():
            raise ReviewError('请登记实际审校人和审校结论。')
        with self.connection(write=True) as db:
            self.require(db, id, revision, 'in_review')
            db.execute('''UPDATE revisions SET reviewer = ?, reviewed_at = ?, change_reason = ?
                WHERE id = ? AND revision = ?''',
                (reviewer.strip(), datetime.now(timezone.utc).isoformat(), change_reason.strip(), id, revision))

    def publish(self, id: str, revision: int, *, today: date):
        with self.connection(write=True) as db:
            row = self.require(db, id, revision, 'in_review')
            if row['reviewer'] is None:
                raise ReviewError('发布前需要人工审校登记。')
            claim = KnowledgeSeed.model_validate_json(row['content'])
            if claim.review_due < today or any(source.accessed_at > today for source in claim.sources):
                raise ReviewError('复核截止日期或来源核验日期与本次发布日期不符。')
            latest = db.execute('''SELECT max(revision) FROM revisions WHERE id = ?
                AND status IN ('published', 'deprecated', 'withdrawn')''', (id,)).fetchone()[0]
            if latest is not None and revision <= latest:
                raise ReviewError(f'该条目已经发布过更新的版本 {latest}。')
            db.execute("UPDATE revisions SET status = 'deprecated' WHERE id = ? AND status = 'published'", (id,))
            db.execute("UPDATE revisions SET status = 'published' WHERE id = ? AND revision = ?", (id, revision))

    def retire(self, id: str, revision: int, status: Literal['deprecated', 'withdrawn'], change_reason: str):
        if status not in ('deprecated', 'withdrawn') or not change_reason.strip():
            raise ReviewError('请提供废止或撤回原因。')
        with self.connection(write=True) as db:
            self.register_baseline(db, id)
            self.require(db, id, revision, 'published')
            db.execute('UPDATE revisions SET status = ?, change_reason = ? WHERE id = ? AND revision = ?',
                       (status, change_reason.strip(), id, revision))

    def current(self) -> dict[str, tuple[KnowledgeSeed, KnowledgeVersion]]:
        if not self.path.exists():
            return {}
        with self.connection() as db:
            rows = db.execute('''SELECT * FROM revisions WHERE status IN ('published', 'deprecated', 'withdrawn')
                ORDER BY revision''').fetchall()
        return {row['id']: (KnowledgeSeed.model_validate_json(row['content']), version(row)) for row in rows}

    def history(self, id: str) -> list[KnowledgeVersion]:
        versions = []
        if self.path.exists():
            with self.connection() as db:
                rows = db.execute('SELECT * FROM revisions WHERE id = ? ORDER BY revision', (id,)).fetchall()
                versions = [version(row) for row in rows]
        baseline = self.baselines.get(id)
        if baseline and not any(item.revision == baseline.revision for item in versions):
            versions.append(self.baseline_version(baseline))
            versions.sort(key=lambda item: item.revision)
        return versions

    def inspect(self, id: str, revision: int) -> tuple[KnowledgeSeed, KnowledgeVersion]:
        if self.path.exists():
            with self.connection() as db:
                row = db.execute('SELECT * FROM revisions WHERE id = ? AND revision = ?', (id, revision)).fetchone()
            if row is not None:
                return KnowledgeSeed.model_validate_json(row['content']), version(row)
        baseline = self.baselines.get(id)
        if baseline and baseline.revision == revision:
            return baseline, self.baseline_version(baseline)
        raise ReviewError(f'没有找到 {id} 的第 {revision} 版。')

    @staticmethod
    def baseline_version(claim: KnowledgeSeed) -> KnowledgeVersion:
        return KnowledgeVersion(revision=claim.revision, status='published', change_reason=SOURCE_CHECK_REASON)


def main():
    from .lifeatlas import seed_knowledge

    parser = argparse.ArgumentParser(description='知涟公共知识审校与发布')
    parser.add_argument('--database', type=Path, default=library_path())
    commands = parser.add_subparsers(dest='command', required=True)
    draft = commands.add_parser('draft')
    source = draft.add_mutually_exclusive_group(required=True)
    source.add_argument('--file', type=Path)
    source.add_argument('--seed')
    draft.add_argument('--reason', required=True)
    for command in ('submit', 'approve', 'publish', 'deprecate', 'withdraw', 'inspect', 'history'):
        action = commands.add_parser(command)
        action.add_argument('id')
        if command != 'history':
            action.add_argument('revision', type=int)
        if command == 'approve':
            action.add_argument('--reviewer', required=True)
        if command in ('approve', 'deprecate', 'withdraw'):
            action.add_argument('--reason', required=True)

    arguments = parser.parse_args()
    seeds = {item.id: item for item in seed_knowledge()}
    registry = KnowledgeRegistry(arguments.database, baselines=tuple(seeds.values()))
    try:
        if arguments.command == 'draft':
            claim = (KnowledgeSeed.model_validate_json(arguments.file.read_bytes())
                     if arguments.file else seeds.get(arguments.seed))
            if claim is None:
                raise ReviewError('未找到种子知识条目。')
            registry.add(claim, arguments.reason)
            id = claim.id
        else:
            id = arguments.id
            if arguments.command == 'inspect':
                claim, saved = registry.inspect(id, arguments.revision)
                print(json.dumps({'claim': claim.model_dump(mode='json'), 'version': saved.model_dump(mode='json')},
                                 ensure_ascii=False, indent=2))
                return
            if arguments.command == 'submit':
                registry.submit(id, arguments.revision)
            elif arguments.command == 'approve':
                registry.approve(id, arguments.revision, reviewer=arguments.reviewer, change_reason=arguments.reason)
            elif arguments.command == 'publish':
                registry.publish(id, arguments.revision, today=datetime.now(timezone.utc).date())
            elif arguments.command in ('deprecate', 'withdraw'):
                status = 'deprecated' if arguments.command == 'deprecate' else 'withdrawn'
                registry.retire(id, arguments.revision, status, arguments.reason)
        print(json.dumps([item.model_dump(mode='json') for item in registry.history(id)], ensure_ascii=False, indent=2))
    except (ReviewError, OSError, ValidationError, sqlite3.Error) as error:
        parser.exit(1, f'{error}\n')


if __name__ == '__main__':
    main()
