package com.loanmanagement.marketplace.application.command;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;

final class StrictCommandDeserializers {

    private StrictCommandDeserializers() {
    }

    static final class CreateOfferRequestDeserializer extends JsonDeserializer<CreateOfferRequestCommand> {

        private static final Set<String> ALLOWED_FIELDS = Set.of(
                "customerRef",
                "walletId",
                "requestedAmountMinorUnits",
                "currency",
                "termMonths",
                "consentGranted",
                "dryRun");

        @Override
        public CreateOfferRequestCommand deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            JsonNode root = requireObjectNode(parser, ctxt, CreateOfferRequestCommand.class);
            rejectUnknownFields(root, ALLOWED_FIELDS, ctxt, CreateOfferRequestCommand.class);

            String customerRef = readOptionalText(root, "customerRef", ctxt, CreateOfferRequestCommand.class);
            String walletId = readOptionalText(root, "walletId", ctxt, CreateOfferRequestCommand.class);
            long amount = readRequiredIntegral(root, "requestedAmountMinorUnits", ctxt, CreateOfferRequestCommand.class);
            String currency = readOptionalText(root, "currency", ctxt, CreateOfferRequestCommand.class);
            int termMonths = readRequiredInt(root, "termMonths", ctxt, CreateOfferRequestCommand.class);
            boolean consentGranted = readRequiredBoolean(root, "consentGranted", ctxt, CreateOfferRequestCommand.class);
            boolean dryRun = readOptionalBoolean(root, "dryRun", ctxt, CreateOfferRequestCommand.class);

            return new CreateOfferRequestCommand(
                    customerRef,
                    walletId,
                    amount,
                    currency,
                    termMonths,
                    consentGranted,
                    dryRun);
        }
    }

    static final class AcceptOfferDeserializer extends JsonDeserializer<AcceptOfferCommand> {

        private static final Set<String> ALLOWED_FIELDS = Set.of("humanApproved", "approverRef");

        @Override
        public AcceptOfferCommand deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
            JsonNode root = requireObjectNode(parser, ctxt, AcceptOfferCommand.class);
            rejectUnknownFields(root, ALLOWED_FIELDS, ctxt, AcceptOfferCommand.class);

            boolean humanApproved = readRequiredBoolean(root, "humanApproved", ctxt, AcceptOfferCommand.class);
            String approverRef = readOptionalText(root, "approverRef", ctxt, AcceptOfferCommand.class);
            return new AcceptOfferCommand(humanApproved, approverRef);
        }
    }

    private static JsonNode requireObjectNode(
            JsonParser parser,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode root = parser.readValueAsTree();
        if (root == null || !root.isObject()) {
            ctxt.reportInputMismatch(targetType, "Request body must be a JSON object");
        }
        return root;
    }

    private static void rejectUnknownFields(
            JsonNode root,
            Set<String> allowedFields,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        Iterator<String> names = root.fieldNames();
        while (names.hasNext()) {
            String field = names.next();
            if (!allowedFields.contains(field)) {
                ctxt.reportInputMismatch(targetType, "Unknown property not allowed: " + field);
            }
        }
    }

    private static String readOptionalText(
            JsonNode root,
            String field,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            ctxt.reportInputMismatch(targetType, field + " must be a string");
        }
        return node.asText();
    }

    private static long readRequiredIntegral(
            JsonNode root,
            String field,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull() || !node.isIntegralNumber() || !node.canConvertToLong()) {
            ctxt.reportInputMismatch(targetType, field + " must be a required 64-bit integer");
        }
        return node.longValue();
    }

    private static int readRequiredInt(
            JsonNode root,
            String field,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull() || !node.isIntegralNumber() || !node.canConvertToInt()) {
            ctxt.reportInputMismatch(targetType, field + " must be a required 32-bit integer");
        }
        return node.intValue();
    }

    private static boolean readRequiredBoolean(
            JsonNode root,
            String field,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull() || !node.isBoolean()) {
            ctxt.reportInputMismatch(targetType, field + " must be a required boolean");
        }
        return node.booleanValue();
    }

    private static boolean readOptionalBoolean(
            JsonNode root,
            String field,
            DeserializationContext ctxt,
            Class<?> targetType) throws IOException {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return false;
        }
        if (!node.isBoolean()) {
            ctxt.reportInputMismatch(targetType, field + " must be a boolean");
        }
        return node.booleanValue();
    }
}
