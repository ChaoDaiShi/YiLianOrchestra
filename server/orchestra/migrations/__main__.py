from argparse import ArgumentParser
from os import environ

from sqlalchemy import create_engine

from . import current_revisions, upgrade_database


def main():
    parser = ArgumentParser(description="Manage the Orchestra database schema")
    parser.add_argument("command", choices=("upgrade", "current"))
    args = parser.parse_args()
    engine = create_engine(environ["DATABASE_URL"])
    try:
        if args.command == "upgrade":
            upgrade_database(engine)
        print(", ".join(current_revisions(engine)) or "unversioned")
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
