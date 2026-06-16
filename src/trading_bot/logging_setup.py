"""Shared logging helpers for running agents/screeners directly as scripts."""

import logging


def enable_console_logging(level: int = logging.INFO) -> None:
    """Configure basic stdout logging for `python -m trading_bot.<module>` runs.

    The scheduler (`main.py`) configures its own file+stream handlers; this is
    only for the standalone `__main__` entry points in each agent/screener.
    """
    logging.basicConfig(level=level)
