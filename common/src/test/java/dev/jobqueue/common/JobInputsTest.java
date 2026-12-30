package dev.jobqueue.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;

class JobInputsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void validatesEmail() throws Exception {
        var valid = json.readTree(""" 
            {"recipient":"demo@example.com","subject":"Welcome"}
            """);
        assertDoesNotThrow(() -> JobInputs.validate(JobType.SIMULATED_EMAIL, valid));
        var invalid = json.readTree("""
            {"recipient":"invalid","subject":"Welcome"}
            """);
        assertThrows(IllegalArgumentException.class, () -> JobInputs.validate(JobType.SIMULATED_EMAIL, invalid));
    }

    @Test void rejectsOversizedResize() throws Exception {
        var payload = json.readTree("""
            {"targetWidth":2049,"targetHeight":10,"imageBase64":"AA=="}
            """);
        assertThrows(IllegalArgumentException.class, () -> JobInputs.validate(JobType.IMAGE_RESIZE, payload));
    }

    @Test void acceptsPngResize() throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        var payload = json.createObjectNode();
        payload.put("imageBase64", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        payload.put("targetWidth", 4);
        payload.put("targetHeight", 3);
        assertDoesNotThrow(() -> JobInputs.validate(JobType.IMAGE_RESIZE, payload));
    }
}
