import asyncio
from pathlib import Path
import sys

ROOT = Path(__file__).parent.parent
sys.path[:0] = [str(ROOT), str(Path(__file__).parent)]

# aiodns, used by Home Assistant, needs this event loop on Windows
if sys.platform == "win32":
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

# Home Assistant only supports Linux: stand-ins for the modules Windows lacks
if sys.platform == "win32":
    import types

    fcntl = types.ModuleType("fcntl")
    fcntl.flock = lambda *args: None
    fcntl.LOCK_EX = fcntl.LOCK_NB = 0
    sys.modules.setdefault("fcntl", fcntl)
    resource = types.ModuleType("resource")
    resource.RLIMIT_NOFILE = 7
    resource.getrlimit = lambda _: (4096, 4096)
    resource.setrlimit = lambda *args: None
    sys.modules.setdefault("resource", resource)
