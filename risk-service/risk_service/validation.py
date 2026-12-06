"""Strict reading of a POST /score body, and errors in LedgerGuard's API format.

The rules and wording follow the Java API (com.ledgerguard.api.JsonBody): the body must be one JSON
object without duplicate keys or trailing content; numbers must be JSON integers (not 25.0, "25" or
true); unknown fields are refused; every field problem is listed, sorted by field.
"""

from __future__ import annotations

import json

from fastapi.responses import JSONResponse

#: LedgerService.MAX_AMOUNT_PAISE: the largest amount a LedgerGuard payment can have.
MAX_AMOUNT_PAISE = 1_000_000_000_000
#: PostgreSQL BIGINT, which holds LedgerGuard's balances.
MAX_BIGINT = 2 ** 63 - 1

#: JSON field -> (raw input name in features.RAW_INPUTS, minimum, maximum, issue when out of range)
FIELDS = {
    "amountPaise": ("amount_paise", 1, MAX_AMOUNT_PAISE, f"must be between 1 and {MAX_AMOUNT_PAISE}"),
    "fromBalancePaise": ("from_balance_paise", 0, MAX_BIGINT, f"must be between 0 and {MAX_BIGINT}"),
    "toBalancePaise": ("to_balance_paise", 0, MAX_BIGINT, f"must be between 0 and {MAX_BIGINT}"),
    "hourOfDay": ("hour_of_day", 0, 23, "must be between 0 and 23"),
    "toPriorIncomingCount": ("to_prior_incoming_count", 0, MAX_BIGINT, f"must be between 0 and {MAX_BIGINT}"),
}


class ApiError(Exception):
    """A refused request: HTTP status, stable code, human-readable message, details (always an object)."""

    def __init__(self, status: int, code: str, message: str, details: dict | None = None,
                 headers: dict | None = None):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message
        self.details = details or {}
        self.headers = headers or {}

    def body(self) -> dict:
        return {"code": self.code, "message": self.message, "details": self.details}

    def response(self) -> JSONResponse:
        return JSONResponse(self.body(), status_code=self.status, headers=self.headers)


def malformed() -> ApiError:
    return ApiError(400, "MALFORMED_JSON", "The request body must be a single valid JSON object.")


def validation_failed(problems: list[tuple[str, str]]) -> ApiError:
    fields = [{"field": field, "issue": issue} for field, issue in sorted(problems)]
    n = len(fields)
    return ApiError(400, "VALIDATION_FAILED", f"The request has {n} invalid field{'' if n == 1 else 's'}.",
                    {"fields": fields})


def for_status(status: int, headers: dict | None = None) -> ApiError:
    """The API error for a status raised by the web framework itself (unknown route, wrong method, ...)."""
    if status == 404:
        return ApiError(404, "NOT_FOUND", "No such endpoint.")
    if status == 405:
        allow = (headers or {}).get("Allow", "")
        methods = [method.strip() for method in allow.split(",") if method.strip()]
        return ApiError(405, "METHOD_NOT_ALLOWED", "This endpoint does not support that HTTP method.",
                        {"allowed": methods} if methods else {}, {"Allow": allow} if allow else {})
    if status == 400:
        return ApiError(400, "BAD_REQUEST", "The request could not be read.")
    return ApiError(500, "INTERNAL_ERROR", "An unexpected error occurred.")


def parse_score_request(body: bytes) -> dict[str, int]:
    """The raw inputs (features.RAW_INPUTS names) from a POST /score body, or ApiError."""
    if not body:
        raise malformed()
    try:
        data = json.loads(body.decode("utf-8"), object_pairs_hook=_refuse_duplicates,
                          parse_constant=_refuse_constant)
    except (UnicodeDecodeError, ValueError):  # json.JSONDecodeError is a ValueError
        raise malformed() from None
    if not isinstance(data, dict):
        raise malformed()

    problems = [(name, "is not a recognised field") for name in data if name not in FIELDS]
    values: dict[str, int] = {}
    for field, (name, low, high, out_of_range) in FIELDS.items():
        value = data.get(field)
        if value is None:
            problems.append((field, "is required"))
        elif type(value) is not int:  # bool is a subclass of int, so isinstance() would accept true
            problems.append((field, "must be a whole number"))
        elif not low <= value <= high:
            problems.append((field, out_of_range))
        else:
            values[name] = value
    if values.get("amount_paise", 0) > values.get("from_balance_paise", MAX_BIGINT):
        # LedgerGuard declines insufficient funds before scoring; the model never saw such payments.
        problems.append(("amountPaise", "must not exceed fromBalancePaise"))
    if problems:
        raise validation_failed(problems)
    return values


def _refuse_duplicates(pairs: list[tuple[str, object]]) -> dict:
    keys = [key for key, _ in pairs]
    if len(set(keys)) != len(keys):
        raise ValueError("duplicate key")
    return dict(pairs)


def _refuse_constant(name: str):
    raise ValueError(f"{name} is not valid JSON")
