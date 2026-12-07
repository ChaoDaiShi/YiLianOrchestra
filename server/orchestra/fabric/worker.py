"""Persistent timer worker. The migration job prepares the database before API startup."""
import logging
from os import environ
from time import sleep

from sqlalchemy import create_engine
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import sessionmaker

from .storage import tick

if __name__ == "__main__":
    engine = create_engine(environ["DATABASE_URL"], pool_pre_ping=True)
    sessions = sessionmaker(engine)
    logging.basicConfig(level=logging.INFO)
    while True:
        try:
            tick(sessions)
        except OperationalError:
            logging.warning("PostgreSQL is temporarily unavailable")
        sleep(1)
