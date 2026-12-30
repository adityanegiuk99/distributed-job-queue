package dev.jobqueue.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.jobqueue.common.JobInputs;
import dev.jobqueue.common.JobView;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

@Component
public class JobHandlers {
    private final ObjectMapper json;
    public JobHandlers(ObjectMapper json) { this.json = json; }

    public JsonNode execute(JobView job) throws IOException, InterruptedException {
        JobInputs.validate(job.type(), job.payload());
        return switch (job.type()) {
            case SIMULATED_EMAIL -> {
                if (job.attempts() <= job.payload().path("failUntilAttempt").asInt(0))
                    throw new IOException("Simulated transient failure");
                Thread.sleep(job.payload().path("delayMs").asLong(0));
                // No email provider is called. Re-execution has no external effect.
                ObjectNode result = json.createObjectNode();
                result.put("simulated", true);
                result.put("recipient", job.payload().get("recipient").asText());
                yield result;
            }
            case IMAGE_RESIZE -> resize(job.payload());
        };
    }

    private JsonNode resize(JsonNode payload) throws IOException {
        BufferedImage input = ImageIO.read(new ByteArrayInputStream(JobInputs.imageBytes(payload)));
        if (input == null) throw new IOException("Could not decode image");
        int width = JobInputs.dimension(payload, "targetWidth");
        int height = JobInputs.dimension(payload, "targetHeight");
        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = output.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(input, 0, 0, width, height, null);
        } finally { graphics.dispose(); }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(output, "png", bytes)) throw new IOException("PNG encoder unavailable");
        ObjectNode result = json.createObjectNode();
        result.put("width", width);
        result.put("height", height);
        result.put("imageBase64", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        return result;
    }
}
