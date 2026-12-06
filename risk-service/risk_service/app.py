"""The risk service: POST /score and GET /health, with LedgerGuard's error format.

    python -m uvicorn risk_service.app:app --host 127.0.0.1 --port 8090

The model loads when the service starts. If it is missing or inconsistent, the service does not start,
rather than answering every request with an error. It has no authentication, so it listens on
127.0.0.1 only, like the Java app.
"""

from __future__ import annotations

from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from starlette.concurrency import run_in_threadpool
from starlette.exceptions import HTTPException as StarletteHTTPException

from risk_service.config import model_dir
from risk_service.features import MODEL_FEATURES
from risk_service.model import RiskModel
from risk_service.validation import ApiError, for_status, parse_score_request


def create_app(model: RiskModel | None = None, directory: Path | None = None) -> FastAPI:
    """The service. Tests pass a model; uvicorn loads the one in RISK_MODEL_DIR or risk-service/models."""

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        app.state.model = model if model is not None else RiskModel.load(directory or model_dir())
        yield

    app = FastAPI(title="LedgerGuard risk service", lifespan=lifespan,
                  docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(ApiError)
    async def refused(request: Request, error: ApiError) -> JSONResponse:
        return error.response()

    @app.exception_handler(StarletteHTTPException)
    async def framework_error(request: Request, error: StarletteHTTPException) -> JSONResponse:
        return for_status(error.status_code, error.headers).response()

    @app.exception_handler(Exception)
    async def unexpected(request: Request, error: Exception) -> JSONResponse:
        # Never send internal details; the server still logs the exception and its traceback.
        return ApiError(500, "INTERNAL_ERROR", "An unexpected error occurred.").response()

    @app.post("/score")
    async def score(request: Request) -> JSONResponse:
        media_type = request.headers.get("content-type", "").split(";")[0].strip().lower()
        if media_type != "application/json":
            raise ApiError(415, "UNSUPPORTED_MEDIA_TYPE", "The request body must be application/json.")
        payment = parse_score_request(await request.body())
        risk_model: RiskModel = request.app.state.model
        # Scoring is blocking CPU work: run it on a worker thread so that concurrent requests are not
        # queued behind it on the event loop. XGBoost releases the GIL and gbtree prediction is thread-safe.
        result = await run_in_threadpool(risk_model.score_payment, **payment)
        return JSONResponse({
            "score": result.score,
            "band": result.band,
            "reasonCodes": [reason.to_json() for reason in result.reasons],
            "modelVersion": risk_model.version,
        })

    @app.get("/health")
    async def health(request: Request) -> JSONResponse:
        risk_model: RiskModel = request.app.state.model
        return JSONResponse({"status": "UP", "model": {
            "version": risk_model.version,
            "features": list(MODEL_FEATURES),
            "thresholds": risk_model.thresholds.to_json(),
        }})

    return app


app = create_app()
