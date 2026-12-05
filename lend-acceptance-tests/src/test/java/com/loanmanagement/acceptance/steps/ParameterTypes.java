package com.loanmanagement.acceptance.steps;

import io.cucumber.java.ParameterType;

public class ParameterTypes {

    public record MoneyAmount(String amountStr, String currency) {
    }

    @ParameterType("\\d+(?:\\.\\d+)? (?:AED|TRY)")
    public MoneyAmount money(String raw) {
        String[] parts = raw.split(" ", 2);
        return new MoneyAmount(parts[0], parts[1]);
    }

    @ParameterType("\\d+(?:\\.\\d+)?%")
    public String percent(String raw) {
        return raw.substring(0, raw.length() - 1);
    }

    @ParameterType("accepted|forbidden|rejected as a conflict|rejected|unauthenticated|declined")
    public String outcome(String value) {
        return value;
    }

    @ParameterType("consent|payment|transfer|loan|case|wallet|mandate|Sharia rule catalogue|main video")
    public String entity(String value) {
        return value;
    }

    @ParameterType("customer|shopper|driver")
    public String role(String value) {
        return value;
    }

    @ParameterType("an|no")
    public String presence(String value) {
        return value;
    }

    @ParameterType("with|without")
    public String withWithout(String value) {
        return value;
    }

    @ParameterType("payee check result|screening outcome|reply outcome|authorisation decision|refusal reason")
    public String resultKind(String value) {
        return value;
    }

    @ParameterType("weekly learning loop|weekly content plan|offer expiry check|BNPL collection for the first due date")
    public String job(String value) {
        return value;
    }

    @ParameterType("opens|has opened")
    public String opens(String value) {
        return value;
    }

    @ParameterType("tops up|has topped up")
    public String topsUp(String value) {
        return value;
    }

    @ParameterType("pays|has paid")
    public String pays(String value) {
        return value;
    }

    @ParameterType("requests|has requested")
    public String requests(String value) {
        return value;
    }

    @ParameterType("accepts|has accepted")
    public String accepts(String value) {
        return value;
    }

    @ParameterType("buys|has bought")
    public String buys(String value) {
        return value;
    }

    @ParameterType("\"([^\"]*)\"")
    public String quoted(String value) {
        return value;
    }

    @ParameterType("-?\\d+(?:\\.\\d+)?")
    public String decimalStr(String value) {
        return value;
    }
}
