"""Protect credentials in account HTTP failures without wrapping streamed bodies."""

from collections.abc import Callable, Coroutine
from typing import Any

from fastapi import HTTPException, Request, Response
from fastapi.routing import APIRoute
from fastapi.exceptions import RequestValidationError
from starlette.datastructures import MutableHeaders
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from src.v2.write_validation import require_unambiguous_json


async def check_account_input(request: Request) -> None:
    # FastAPI validates the decoded model. Check the original bytes as well,
    # before a duplicated role, password or account identifier can be acted on.
    if request.method not in {"POST", "PATCH", "PUT"}:
        return
    raw = await request.body()
    if raw:
        try:
            require_unambiguous_json(raw)
        except HTTPException as exc:
            if exc.status_code != 422:
                raise
            raise RequestValidationError([]) from exc


class AccountRoute(APIRoute):
    """Keep sensitive field errors private regardless of the router's mount prefix."""

    def get_route_handler(self) -> Callable[[Request], Coroutine[Any, Any, Response]]:
        original = super().get_route_handler()

        async def handler(request: Request) -> Response:
            try:
                return await original(request)
            except RequestValidationError:
                # Even a validation location can contain a key supplied by the caller.
                # Raise through function-scoped transaction finalizers so pending writes roll back.
                raise HTTPException(
                    status_code=422,
                    detail=[
                        {
                            "loc": ["body"],
                            "msg": "Invalid request",
                            "type": "invalid_request",
                        }
                    ],
                ) from None

        return handler


class ApiResponsePrivacy:
    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        path = scope["path"]
        mount = scope.get("root_path", "").rstrip("/")
        if not any(
            path == root or path.startswith(root + "/")
            for root in ("/api", mount + "/api")
        ):
            await self.app(scope, receive, send)
            return

        async def private_send(message: Message) -> None:
            if message["type"] == "http.response.start":
                MutableHeaders(scope=message)["Cache-Control"] = "private, no-store"
            await send(message)

        await self.app(scope, receive, private_send)
