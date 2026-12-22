package com.example.common.image;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.common.exception.ServiceUnavailableBusinessException;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class ImageUtilTest {

    @Mock
    private ImageOptimizationMetricsService metricsService;

    @InjectMocks
    private ImageUtil imageUtil;

    @Test
    void getImageDimension_readsPngMetadataWithoutFullDecode() throws IOException {
        byte[] hugeDimensionPng = minimalPng(8192, 8192);

        ImageUtil.ImageDimension dimension = imageUtil.getImageDimension(hugeDimensionPng);

        assertThat(dimension.width()).isEqualTo(8192);
        assertThat(dimension.height()).isEqualTo(8192);
    }

    @Test
    void process_rejectsWith503InsteadOfStoringOriginalWhenNoPermit() {
        exhaustPermits();
        ReflectionTestUtils.setField(imageUtil, "webpAvailable", true);

        assertThatThrownBy(() -> imageUtil.process(pngUpload()))
                .isInstanceOf(ServiceUnavailableBusinessException.class);
        assertThatThrownBy(() -> imageUtil.processProfileImage(pngUpload()))
                .isInstanceOf(ServiceUnavailableBusinessException.class);
        assertThatThrownBy(() -> imageUtil.processFeedProfileImage(pngUpload()))
                .isInstanceOf(ServiceUnavailableBusinessException.class);
    }

    @Test
    void processFeedProfileImage_releasesPermitAfterSuccessAndAfterFallback() throws IOException {
        Semaphore permits = new Semaphore(1);
        ReflectionTestUtils.setField(imageUtil, "processingPermits", permits);

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", png);
        imageUtil.processFeedProfileImage(
                new MockMultipartFile("file", "a.png", "image/png", png.toByteArray()));
        assertThat(permits.availablePermits()).isEqualTo(1);

        imageUtil.processFeedProfileImage(pngUpload());
        assertThat(permits.availablePermits()).isEqualTo(1);
    }

    private void exhaustPermits() {
        ReflectionTestUtils.setField(imageUtil, "processingPermits", new Semaphore(0));
        ReflectionTestUtils.setField(imageUtil, "processingAcquireTimeoutMillis", 10L);
    }

    private MockMultipartFile pngUpload() {
        return new MockMultipartFile("file", "broken.png", "image/png", new byte[] {1, 2, 3});
    }

    private byte[] minimalPng(int width, int height) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        DataOutputStream dataOutput = new DataOutputStream(output);
        dataOutput.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});

        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        DataOutputStream ihdrData = new DataOutputStream(ihdr);
        ihdrData.writeInt(width);
        ihdrData.writeInt(height);
        ihdrData.writeByte(8);
        ihdrData.writeByte(2);
        ihdrData.writeByte(0);
        ihdrData.writeByte(0);
        ihdrData.writeByte(0);

        writeChunk(dataOutput, "IHDR", ihdr.toByteArray());
        writeChunk(dataOutput, "IEND", new byte[0]);
        return output.toByteArray();
    }

    private void writeChunk(DataOutputStream output, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc32 = new CRC32();
        crc32.update(typeBytes);
        crc32.update(data);

        output.writeInt(data.length);
        output.write(typeBytes);
        output.write(data);
        output.writeInt((int) crc32.getValue());
    }
}
