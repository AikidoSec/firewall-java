package dev.aikido.agent_api.helpers.patterns;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

public final class LooksLikeJWT {
    private static final Gson DEFAULT_GSON = new Gson();
    private static final Gson STRUCTURED_GSON = new GsonBuilder()
            .setObjectToNumberStrategy(reader -> {
                String number = reader.nextString();
                if (number.indexOf('.') >= 0 || number.indexOf('e') >= 0 || number.indexOf('E') >= 0) {
                    return Double.valueOf(number);
                }
                var integer = new BigInteger(number);
                if (integer.bitLength() <= 31) {
                    return integer.intValue();
                }
                if (integer.bitLength() <= 63) {
                    return integer.longValue();
                }
                return integer;
            })
            .create();

    private LooksLikeJWT() {}

    public static boolean hasJwtShape(String jwt) {
        // Match split("\\.") semantics without allocating segments when no payload budget remains.
        int end = jwt.length();
        while (end > 0 && jwt.charAt(end - 1) == '.') {
            end--;
        }
        int first = jwt.indexOf('.');
        int second = first < 0 ? -1 : jwt.indexOf('.', first + 1);
        int third = second < 0 ? -1 : jwt.indexOf('.', second + 1);
        boolean hasNoExtraSegment = third < 0 || third >= end;
        return second >= 0 && second < end && hasNoExtraSegment;
    }

    public static Result tryDecodeAsJwt(String jwt) {
        return tryDecodeAsJwt(jwt, DEFAULT_GSON);
    }

    public static Result tryDecodeStructuredJwt(String jwt) {
        return tryDecodeAsJwt(jwt, STRUCTURED_GSON);
    }

    private static Result tryDecodeAsJwt(String jwt, Gson gson) {
        // Check if the JWT contains the required parts
        if (jwt == null || !jwt.contains(".")) {
            return new Result(false, null);
        }

        String[] parts = jwt.split("\\.");

        // Ensure there are exactly 3 parts
        if (parts.length != 3) {
            return new Result(false, null);
        }

        try {
            // Decode the middle part (payload) of the JWT
            String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);

            Map<String, Object> jwtPayload = gson.fromJson(payload, new TypeToken<Map<String, Object>>() {}.getType());

            return new Result(true, jwtPayload);
        } catch (IllegalArgumentException | JsonParseException ignored) {
            // A dotted string can have an invalid Base64 or JSON payload without being a scan failure.
            return new Result(false, null);
        }
    }

    // Helper class to hold the result
    public record Result(boolean success, Map<String, Object> payload) {
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Result)) return false;
            Result result = (Result) o;
            return success == result.success && Objects.equals(payload, result.payload);
        }

        @Override
        public String toString() {
            return "Result{" + "success=" + success + ", payload=" + payload + '}';
        }
    }
}
