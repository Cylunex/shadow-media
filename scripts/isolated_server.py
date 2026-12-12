"""A disposable loopback listener for the Media integration suites."""
from contextlib import contextmanager
import socket
from threading import Thread
import time

import uvicorn


@contextmanager
def serve(app, *, lifespan="off"):
    with socket.socket(socket.AF_INET) as listener:
        listener.bind(("127.0.0.1", 0))
        host, port = listener.getsockname()
        server = uvicorn.Server(uvicorn.Config(app, lifespan=lifespan, access_log=False, log_level="warning"))
        thread = Thread(target=server.run, kwargs={"sockets": [listener]}, daemon=True)
        thread.start()
        try:
            deadline = time.monotonic() + 10
            while not server.started:
                if not thread.is_alive() or time.monotonic() >= deadline:
                    raise RuntimeError("Isolated test server did not start")
                time.sleep(0.05)
            yield f"http://{host}:{port}/"
        finally:
            server.should_exit = True
            thread.join(timeout=10)
