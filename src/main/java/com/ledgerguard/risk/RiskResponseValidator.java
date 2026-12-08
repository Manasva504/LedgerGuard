package com.ledgerguard.risk;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Strict reading of a POST /score response (risk-service/README.md). Anything that is not exactly a valid
 * response is refused, so the fallback rules decide instead (D7). Unknown fields are refused too: the two
 * services are released together, and a contract drift must show up, not pass silently.
 */
final class RiskResponseValidator {

    /** Larger bodies are refused before parsing. A real response is about 300 bytes. */
    static final int MAX_BODY_BYTES = 8 * 1024;

    static final Set<String> REASON_CODES = Set.of("AMOUNT", "SOURCE_BALANCE", "DESTINATION_BALANCE",
            "AMOUNT_TO_SOURCE_BALANCE", "HOUR_OF_DAY", "DESTINATION_PRIOR_PAYMENTS");
    private static final Set<String> FIELDS = Set.of("score", "band", "reasonCodes", "modelVersion");
    private static final Set<String> REASON_FIELDS = Set.of("code", "value", "contribution");
    private static final int MAX_REASONS = 3;
    private static final Pattern MODEL_VERSION = Pattern.compile("xgb-[0-9a-f]{12}");

    private static final JsonMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private RiskResponseValidator() {
    }

    static RiskDecision parse(byte[] body) throws InvalidRiskResponseException {
        if (body.length == 0) {
            throw new InvalidRiskResponseException("body is empty");
        }
        if (body.length > MAX_BODY_BYTES) {
            throw new InvalidRiskResponseException("body larger than " + MAX_BODY_BYTES + " bytes");
        }
        JsonNode root;
        try {
            String text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body)).toString();
            root = STRICT.readTree(text);
        } catch (CharacterCodingException e) {
            throw new InvalidRiskResponseException("body is not UTF-8");
        } catch (JacksonException e) {
            throw new InvalidRiskResponseException("body is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidRiskResponseException("body is not a JSON object");
        }
        checkFields(root, FIELDS, "");

        double score = finiteNumber(root.get("score"), "score");
        if (score < 0 || score > 1) {
            throw new InvalidRiskResponseException("score " + score + " is not between 0 and 1");
        }
        RiskBand band = band(root.get("band"));
        List<ReasonCode> reasons = reasons(root.get("reasonCodes"));
        JsonNode version = root.get("modelVersion");
        if (!version.isString() || !MODEL_VERSION.matcher(version.asString()).matches()) {
            throw new InvalidRiskResponseException("modelVersion " + quote(version) + " is not xgb- and 12 hex digits");
        }
        return RiskDecision.model(score, band, reasons, version.asString());
    }

    private static RiskBand band(JsonNode node) throws InvalidRiskResponseException {
        if (node.isString()) {
            for (RiskBand band : RiskBand.values()) {
                if (band.name().equals(node.asString())) {
                    return band;
                }
            }
        }
        throw new InvalidRiskResponseException("band " + quote(node) + " is not ALLOW, REVIEW or DECLINE");
    }

    private static List<ReasonCode> reasons(JsonNode node) throws InvalidRiskResponseException {
        if (!node.isArray()) {
            throw new InvalidRiskResponseException("reasonCodes is not an array");
        }
        if (node.size() > MAX_REASONS) {
            throw new InvalidRiskResponseException("reasonCodes has " + node.size() + " entries, at most " + MAX_REASONS);
        }
        List<ReasonCode> reasons = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode reason = node.get(i);
            String where = "reasonCodes[" + i + "]";
            if (!reason.isObject()) {
                throw new InvalidRiskResponseException(where + " is not an object");
            }
            checkFields(reason, REASON_FIELDS, where + ".");
            JsonNode code = reason.get("code");
            if (!code.isString() || !REASON_CODES.contains(code.asString())) {
                throw new InvalidRiskResponseException(where + ".code " + quote(code) + " is not a known reason code");
            }
            JsonNode value = reason.get("value");
            double asDouble = finiteNumber(value, where + ".value");
            Number number = value.isIntegralNumber() && value.canConvertToLong() ? (Number) value.longValue() : asDouble;
            double contribution = finiteNumber(reason.get("contribution"), where + ".contribution");
            reasons.add(new ReasonCode(code.asString(), number, contribution));
        }
        return reasons;
    }

    /** Exactly these fields: none missing, none extra. */
    private static void checkFields(JsonNode object, Set<String> expected, String prefix)
            throws InvalidRiskResponseException {
        Set<String> present = new TreeSet<>(object.propertyNames());
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(present);
        if (!missing.isEmpty()) {
            throw new InvalidRiskResponseException("missing field " + prefix + missing.iterator().next());
        }
        present.removeAll(expected);
        if (!present.isEmpty()) {
            throw new InvalidRiskResponseException("unknown field " + prefix + present.iterator().next());
        }
    }

    private static double finiteNumber(JsonNode node, String field) throws InvalidRiskResponseException {
        if (node == null || !node.isNumber()) {
            throw new InvalidRiskResponseException(field + " " + quote(node) + " is not a number");
        }
        double value = node.doubleValue();
        if (!Double.isFinite(value)) {
            throw new InvalidRiskResponseException(field + " is not finite");
        }
        return value;
    }

    private static String quote(JsonNode node) {
        String text = node == null ? "null" : node.toString();
        return text.length() > 40 ? text.substring(0, 40) + "..." : text;
    }
}
