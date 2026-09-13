from __future__ import annotations

import sys
from typing import Sequence


def main(argv: Sequence[str] | None = None) -> int:
    """Default to the production-Kotlin parity baseline; keep Python as an explicit experiment."""
    arguments = list(sys.argv[1:] if argv is None else argv)
    if arguments and arguments[0] == "experimental":
        from .pipeline import main as experimental_main

        return experimental_main(arguments[1:])
    from .app_parity import main as parity_main

    return parity_main(arguments)
