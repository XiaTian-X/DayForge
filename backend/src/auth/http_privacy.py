"""Protect credentials in account HTTP failures without wrapping streamed bodies."""

from fastapi import HTTPException, Request, Response
from fastapi.exception_handlers import request_validation_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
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


def _account_request(scope: Scope) -> bool:
    path = scope["path"]
    return path.startswith("/api/v1/") or path.removeprefix(
        scope.get("root_path", "")
    ).startswith("/api/v1/")


async def validation_failure(request: Request, exc: Exception) -> Response:
    if not isinstance(exc, RequestValidationError):
        raise exc
    if not _account_request(request.scope):
        return await request_validation_exception_handler(request, exc)
    # Even error locations and messages can include attacker-controlled keys
    # or values. Keep the documented validation shape with fixed fields only.
    return JSONResponse(
        status_code=422,
        content={
            "detail": [
                {"loc": ["body"], "msg": "Invalid request", "type": "invalid_request"}
            ]
        },
    )


class AccountResponsePrivacy:
    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http" or not (
            _account_request(scope)
            or scope["path"]
            .removeprefix(scope.get("root_path", ""))
            .startswith("/api/v2/")
        ):
            await self.app(scope, receive, send)
            return

        async def private_send(message: Message) -> None:
            if message["type"] == "http.response.start":
                MutableHeaders(scope=message)["Cache-Control"] = "private, no-store"
            await send(message)

        await self.app(scope, receive, private_send)
