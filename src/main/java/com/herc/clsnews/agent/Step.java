package com.herc.clsnews.agent;

public record Step(String k, String label, String value, String hint) {

    public static Step of(String k, String label, String value) {
        return new Step(k, label, value, null);
    }
}
