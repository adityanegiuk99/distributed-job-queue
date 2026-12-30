package dev.jobqueue.common;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Base64;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

public final class JobInputs {
    private JobInputs() {}

    public static void validate(JobType type, JsonNode payload) {
        if (payload == null || !payload.isObject()) throw new IllegalArgumentException("payload must be an object");
        switch (type) {
            case SIMULATED_EMAIL -> {
                String recipient = text(payload, "recipient", 254);
                if (!recipient.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))
                    throw new IllegalArgumentException("recipient must be an email address");
                text(payload, "subject", 200);
                if (payload.has("delayMs")) {
                    var delay = payload.get("delayMs");
                    if (!delay.isIntegralNumber() || !delay.canConvertToInt() || delay.intValue() < 0 || delay.intValue() > 120000)
                        throw new IllegalArgumentException("delayMs must be an integer from 0 to 120000");
                }
                if (payload.has("failUntilAttempt")) {
                    var attempt = payload.get("failUntilAttempt");
                    if (!attempt.isIntegralNumber() || !attempt.canConvertToInt() || attempt.intValue() < 0 || attempt.intValue() > 5)
                        throw new IllegalArgumentException("failUntilAttempt must be an integer from 0 to 5");
                }
            }
            case IMAGE_RESIZE -> {
                dimension(payload, "targetWidth");
                dimension(payload, "targetHeight");
                imageBytes(payload);
            }
        }
    }

    public static int dimension(JsonNode payload, String name) {
        JsonNode value = payload.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < 1 || value.intValue() > 2048)
            throw new IllegalArgumentException(name + " must be an integer from 1 to 2048");
        return value.intValue();
    }

    public static byte[] imageBytes(JsonNode payload) {
        String encoded = text(payload, "imageBase64", 1_400_000);
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > 1_048_576) throw new IllegalArgumentException("image exceeds 1 MiB");
            try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw new IllegalArgumentException("unsupported image");
                ImageReader reader = readers.next();
                try {
                    reader.setInput(stream, true, true);
                    String format = reader.getFormatName();
                    if (!(format.equalsIgnoreCase("png") || format.equalsIgnoreCase("jpeg")))
                        throw new IllegalArgumentException("image must be PNG or JPEG");
                    long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                    if (pixels < 1 || pixels > 4_000_000) throw new IllegalArgumentException("image exceeds pixel limit");
                } finally { reader.dispose(); }
            }
            return bytes;
        } catch (IOException e) { throw new IllegalArgumentException("invalid image", e); }
    }

    private static String text(JsonNode payload, String name, int max) {
        JsonNode value = payload.get(name);
        if (value == null || !value.isTextual() || value.textValue().isBlank() || value.textValue().length() > max)
            throw new IllegalArgumentException(name + " must be nonblank and within the length limit");
        return value.textValue();
    }
}
