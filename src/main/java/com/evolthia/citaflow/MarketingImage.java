package com.evolthia.citaflow;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.*;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/** Decode only JPEG/PNG; bound dimensions, discard metadata, and compress for email transport. */
final class MarketingImage {
    static final int MAX_UPLOAD = 20 * 1024 * 1024;
    static final int MAX_MAIL_BYTES = 1_000_000;
    private static final int MAX_DIMENSION = 1600;
    private MarketingImage() {}

    static byte[] optimize(MultipartFile file) {
        if (file == null || file.isEmpty()) return null;
        if (file.getSize() > MAX_UPLOAD) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                "La imagen no puede superar 20 MB.");
        try (var stream = file.getInputStream(); var input = new MemoryCacheImageInputStream(stream)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!"JPEG".equalsIgnoreCase(format) && !"PNG".equalsIgnoreCase(format)) throw invalid();
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 16000 || height > 16000
                        || (long) width * height > 64_000_000) throw invalid();
                int sampling = Math.max(1, Math.max(width, height) / MAX_DIMENSION);
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(sampling, sampling, 0, 0);
                BufferedImage decoded = reader.read(0, param);
                double scale = Math.min(1.0, (double) MAX_DIMENSION / Math.max(decoded.getWidth(), decoded.getHeight()));
                var output = new BufferedImage(Math.max(1, (int) (decoded.getWidth()*scale)),
                        Math.max(1, (int) (decoded.getHeight()*scale)), BufferedImage.TYPE_INT_RGB);
                var graphics = output.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, output.getWidth(), output.getHeight());
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(decoded, 0, 0, output.getWidth(), output.getHeight(), null);
                } finally { graphics.dispose(); decoded.flush(); }
                try {
                    for (float quality : new float[]{.87f, .72f, .55f, .35f}) {
                        byte[] jpeg = encode(output, quality);
                        if (jpeg.length <= MAX_MAIL_BYTES) return jpeg;
                    }
                } finally { output.flush(); }
                throw invalid();
            } finally { reader.dispose(); }
        } catch (IOException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static byte[] encode(BufferedImage image, float quality) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("JPEG").next();
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            var param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(image, null, null), param);
            output.flush();
        } finally { writer.dispose(); }
        return bytes.toByteArray();
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Usa una imagen JPG o PNG válida (máximo 20 MB y 64 megapíxeles).");
    }
}
