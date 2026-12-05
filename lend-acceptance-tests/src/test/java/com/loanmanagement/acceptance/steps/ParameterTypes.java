package com.loanmanagement.acceptance.steps;

import io.cucumber.java.ParameterType;

public class ParameterTypes {

    @ParameterType("\"([^\"]*)\"")
    public String quoted(String value) {
        return value;
    }

    @ParameterType("-?\\d+(?:\\.\\d+)?")
    public String decimalStr(String value) {
        return value;
    }
}
