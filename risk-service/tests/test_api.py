"""POST /score and GET /health, served with the committed model, and LedgerGuard's error format."""

from __future__ import annotations

import json

import pytest
from fastapi.testclient import TestClient

from risk_service.app import create_app
from risk_service.features import MODEL_FEATURES, RAW_INPUTS, feature_matrix
from risk_service.model import REASON_CODES
from risk_service.validation import FIELDS, MAX_BIGINT
from tests.helpers import COMMITTED_META

#: Empties a 2.5 lakh rupee account into an empty, never-paid account at 03:00.
DRAIN = {"amountPaise": 25_000_000, "fromBalancePaise": 25_000_000, "toBalancePaise": 0, "hourOfDay": 3,
         "toPriorIncomingCount": 0}
JSON_NAME = {raw: field for field, (raw, *_rest) in FIELDS.items()}
FEATURE_OF = {code: feature for feature, code in REASON_CODES.items()}


def post(client, body, content_type: str | None = "application/json"):
    content = body if isinstance(body, (bytes, str)) else json.dumps(body)
    headers = {"Content-Type": content_type} if content_type is not None else {}
    return client.post("/score", content=content, headers=headers)


def error(response, status: int) -> dict:
    assert response.status_code == status
    assert response.headers["content-type"] == "application/json"
    body = response.json()
    assert list(body) == ["code", "message", "details"]
    return body


def test_scores_a_payment(client, committed_model):
    response = post(client, DRAIN)
    assert response.status_code == 200
    body = response.json()
    assert list(body) == ["score", "band", "reasonCodes", "modelVersion"]
    expected = committed_model.score_payment(25_000_000, 25_000_000, 0, 3, 0)
    assert body["score"] == expected.score
    assert 0.0 <= body["score"] <= 1.0
    assert body["band"] == committed_model.thresholds.band(body["score"]) == "DECLINE"
    assert body["modelVersion"] == committed_model.version


def test_reason_codes_name_the_features_that_pushed_towards_fraud(client):
    codes = post(client, DRAIN).json()["reasonCodes"]
    assert 1 <= len(codes) <= 3
    assert all(list(code) == ["code", "value", "contribution"] for code in codes)
    contributions = [code["contribution"] for code in codes]
    assert contributions == sorted(contributions, reverse=True)
    assert min(contributions) >= 0.01
    # each value is the feature's value for this payment
    features = dict(zip(MODEL_FEATURES, feature_matrix(25_000_000, 25_000_000, 0, 3, 0)[0].tolist()))
    for code in codes:
        assert code["value"] == features[FEATURE_OF[code["code"]]]
    assert "AMOUNT_TO_SOURCE_BALANCE" in [code["code"] for code in codes]


@pytest.mark.parametrize("example", COMMITTED_META["golden_examples"], ids=lambda e: e["name"])
def test_golden_examples_through_the_api(client, example):
    body = post(client, {JSON_NAME[name]: example[name] for name in RAW_INPUTS}).json()
    assert body["score"] == pytest.approx(example["score"], abs=1e-6)
    assert body["band"] == example["band"]
    assert [code["code"] for code in body["reasonCodes"]] == example["reason_codes"]


def test_a_charset_parameter_is_accepted(client):
    assert post(client, DRAIN, "application/json; charset=utf-8").status_code == 200


def test_health(client, committed_model):
    response = client.get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "UP", "model": {
        "version": committed_model.version, "features": list(MODEL_FEATURES),
        "thresholds": committed_model.thresholds.to_json()}}


# --- validation errors (400, LedgerGuard's format) ---

def test_every_missing_field_is_listed_in_field_order(client):
    body = error(post(client, {"amountPaise": 100}), 400)
    assert body == {"code": "VALIDATION_FAILED", "message": "The request has 4 invalid fields.", "details": {
        "fields": [{"field": "fromBalancePaise", "issue": "is required"},
                   {"field": "hourOfDay", "issue": "is required"},
                   {"field": "toBalancePaise", "issue": "is required"},
                   {"field": "toPriorIncomingCount", "issue": "is required"}]}}


def test_null_counts_as_missing(client):
    body = error(post(client, {**DRAIN, "hourOfDay": None}), 400)
    assert body["message"] == "The request has 1 invalid field."
    assert body["details"]["fields"] == [{"field": "hourOfDay", "issue": "is required"}]


@pytest.mark.parametrize("raw_value", ["3.0", "3e0", "2.5", '"3"', "true", "[3]", "{}"])
def test_numbers_must_be_json_integers(client, raw_value):
    raw = json.dumps({**DRAIN, "hourOfDay": "PLACEHOLDER"}).replace('"PLACEHOLDER"', raw_value)
    body = error(post(client, raw), 400)
    assert body["code"] == "VALIDATION_FAILED"
    assert body["details"]["fields"] == [{"field": "hourOfDay", "issue": "must be a whole number"}]


@pytest.mark.parametrize("field, value, issue", [
    ("amountPaise", 0, "must be between 1 and 1000000000000"),
    ("amountPaise", 1_000_000_000_001, "must be between 1 and 1000000000000"),
    ("fromBalancePaise", -1, f"must be between 0 and {MAX_BIGINT}"),
    ("toBalancePaise", MAX_BIGINT + 1, f"must be between 0 and {MAX_BIGINT}"),
    ("hourOfDay", 24, "must be between 0 and 23"),
    ("hourOfDay", -1, "must be between 0 and 23"),
    ("toPriorIncomingCount", -5, f"must be between 0 and {MAX_BIGINT}"),
])
def test_values_out_of_range_are_refused(client, field, value, issue):
    body = error(post(client, {**DRAIN, field: value}), 400)
    assert body["details"]["fields"] == [{"field": field, "issue": issue}]


def test_an_amount_above_the_balance_is_refused(client):
    """LedgerGuard declines insufficient funds before scoring, so the model never saw such a payment."""
    body = error(post(client, {**DRAIN, "amountPaise": 25_000_001}), 400)
    assert body["details"]["fields"] == [{"field": "amountPaise", "issue": "must not exceed fromBalancePaise"}]


def test_unknown_fields_are_refused_including_leaking_columns(client):
    body = error(post(client, {**DRAIN, "newbalanceOrig": 0, "isFlaggedFraud": 1}), 400)
    assert body["message"] == "The request has 2 invalid fields."
    assert body["details"]["fields"] == [{"field": "isFlaggedFraud", "issue": "is not a recognised field"},
                                         {"field": "newbalanceOrig", "issue": "is not a recognised field"}]


@pytest.mark.parametrize("raw", [
    b"", b"not json", b"[1, 2]", b'"text"', b"null", b"{} {}", b'{"amountPaise": 1, "amountPaise": 2}',
    b'{"amountPaise": NaN}', b'{"amountPaise": Infinity}', b"\xff\xfe{}",
])
def test_anything_but_one_json_object_is_malformed(client, raw):
    assert error(post(client, raw), 400) == {
        "code": "MALFORMED_JSON", "message": "The request body must be a single valid JSON object.", "details": {}}


@pytest.mark.parametrize("content_type", ["text/plain", "application/x-www-form-urlencoded", None])
def test_only_json_is_accepted(client, content_type):
    assert error(post(client, DRAIN, content_type), 415) == {
        "code": "UNSUPPORTED_MEDIA_TYPE", "message": "The request body must be application/json.", "details": {}}


# --- errors raised outside the endpoints ---

def test_unknown_endpoint(client):
    assert error(client.get("/nowhere"), 404) == {"code": "NOT_FOUND", "message": "No such endpoint.", "details": {}}


@pytest.mark.parametrize("path", ["/docs", "/redoc", "/openapi.json"])
def test_no_generated_documentation_is_served(client, path):
    assert error(client.get(path), 404)["code"] == "NOT_FOUND"


def test_wrong_method(client):
    response = client.get("/score")
    assert error(response, 405) == {"code": "METHOD_NOT_ALLOWED",
                                    "message": "This endpoint does not support that HTTP method.",
                                    "details": {"allowed": ["POST"]}}
    assert response.headers["allow"] == "POST"


class BrokenModel:
    version = "broken"

    def score_payment(self, **_payment):
        raise RuntimeError("secret internal detail")


def test_unexpected_errors_reveal_nothing():
    with TestClient(create_app(model=BrokenModel()), raise_server_exceptions=False) as client:
        response = post(client, DRAIN)
    assert error(response, 500) == {"code": "INTERNAL_ERROR", "message": "An unexpected error occurred.",
                                    "details": {}}
    assert "secret" not in response.text
