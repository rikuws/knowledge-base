"""CocoIndex-powered repository indexing worker."""

import os

# Private repository indexing does not emit third-party telemetry by default.
os.environ.setdefault("COCOINDEX_DISABLE_USAGE_TRACKING", "1")

__version__ = "0.1.0"
