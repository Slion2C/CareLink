package com.carelink.inpatient.application.emr;

import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmrPdfTest {

    @Test
    void chineseTitleAndSectionStayReadable() throws IOException {
        byte[] pdf = EmrPdf.render("入院记录", List.of(
                "recordId=1",
                "hash=abc123",
                "section chiefComplaint 主诉",
                "胸痛2天，患者2天前劳力后胸骨后闷痛。"
        ));
        assertThat(pdf.length).isGreaterThan(100);
        assertThat(new String(pdf, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
        PdfReader reader = new PdfReader(pdf);
        try {
            String text = new PdfTextExtractor(reader).getTextFromPage(1);
            assertThat(text).contains("入院记录");
            assertThat(text).contains("主诉");
            assertThat(text).contains("胸痛2天");
        } finally {
            reader.close();
        }
    }
}
