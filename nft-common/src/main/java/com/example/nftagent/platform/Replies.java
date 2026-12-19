package com.example.nftagent.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Reads the JSON object every agent is asked to reply with. */
public final class Replies {
    private static final ObjectMapper JSON = new ObjectMapper();

    private Replies() {
    }

    /**
     * The outermost JSON object in a model's answer, if it has the required field. The model may
     * wrap it in a code fence or a sentence, so only the part from the first { to the last } is read.
     */
    public static JsonNode object(String answer, String requiredField) {
        int start = answer.indexOf('{');
        int end = answer.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(answer.substring(start, end + 1));
            return node.isObject() && node.has(requiredField) ? node : null;
        } catch (Exception e) {
            return null;
        }
    }
}
