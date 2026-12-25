"""Optional single-process loopback reference for benchmark.py. Never use in production."""
from contextlib import asynccontextmanager
import json
import secrets
import sys

from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, ConfigDict
import uvicorn


class Lookup(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: str


class ReferenceServer(uvicorn.Server):
    async def startup(self, sockets=None):
        await super().startup(sockets)
        if not self.should_exit:
            port = self.servers[0].sockets[0].getsockname()[1]
            print(json.dumps({"event": "server.ready", "port": port}, separators=(",", ":")), flush=True)


def main():
    config = json.load(sys.stdin)
    authorization = ("Bearer " + config["token"]).encode()
    pool = None
    if config["postgres"]:
        from psycopg_pool import AsyncConnectionPool
        pool = AsyncConnectionPool(config["postgres"], open=False, min_size=0, max_size=4,
                                   kwargs={"autocommit": True, "prepare_threshold": 1})

    @asynccontextmanager
    async def lifespan(app):
        if pool is None:
            yield
        else:
            async with pool:
                async with pool.connection() as connection:
                    await connection.execute("SELECT id, username, avatar FROM kotandem.users LIMIT 0")
                yield

    app = FastAPI(lifespan=lifespan)

    @app.post("/rpc/v1.user.get")
    async def get(request: Lookup, auth: str = Header("", alias="Authorization")):
        if not secrets.compare_digest(auth.encode(), authorization):
            raise HTTPException(401)
        if request.id != "10001":
            raise HTTPException(403)
        if pool is None:
            return {"id": request.id, "username": "Ada"}
        async with pool.connection() as connection:
            cursor = await connection.execute(
                "SELECT id, username, avatar FROM kotandem.users WHERE id = %s", (request.id,))
            row = await cursor.fetchone()
        if not row:
            raise HTTPException(404)
        return {"id": row[0], "username": row[1]}

    ReferenceServer(uvicorn.Config(app, host="127.0.0.1", port=0, access_log=False, log_level="warning")).run()


if __name__ == "__main__":
    main()
