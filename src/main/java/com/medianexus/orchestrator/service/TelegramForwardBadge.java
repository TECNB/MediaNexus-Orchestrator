package com.medianexus.orchestrator.service;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import org.springframework.stereotype.Component;

/** Burns the shipped「当日最佳」ribbon the same way MetaTube scales zimu.png: height / 5, top-left. */
@Component
public class TelegramForwardBadge {
    private final BufferedImage badge;
    private final BufferedImage featured;

    public TelegramForwardBadge() throws IOException {
        badge = load("/telegram/dangri.png");
        featured = load("/telegram/featured.png");
    }

    private static BufferedImage load(String resource) throws IOException {
        try (InputStream input = TelegramForwardBadge.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException(resource + " 角标缺失");
            }
            BufferedImage image = ImageIO.read(input);
            if (image == null) {
                throw new IOException(resource + " 角标无法读取");
            }
            return image;
        }
    }

    public byte[] apply(byte[] posterBytes) throws IOException {
        return apply(posterBytes, badge);
    }

    byte[] featured(byte[] posterBytes) throws IOException {
        return apply(posterBytes, featured);
    }

    private byte[] apply(byte[] posterBytes, BufferedImage badge) throws IOException {
        BufferedImage poster = ImageIO.read(new ByteArrayInputStream(posterBytes));
        if (poster == null) {
            throw new IOException("主海报无法读取");
        }
        int height = Math.max(1, poster.getHeight() / 5);
        int width = Math.max(1, (int) ((double) height / badge.getHeight() * badge.getWidth()));
        BufferedImage canvas = new BufferedImage(poster.getWidth(), poster.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = canvas.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(poster, 0, 0, null);
            graphics.drawImage(badge, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return jpeg(canvas);
    }

    private byte[] jpeg(BufferedImage image) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (ImageOutputStream imageOutput = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(imageOutput);
            ImageWriteParam parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(0.9f);
            writer.write(null, new IIOImage(image, null, null), parameters);
        } finally {
            writer.dispose();
        }
        return output.toByteArray();
    }
}
