package com.carelink.inpatient.application.emr;

import com.lowagie.text.Document;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Paragraph;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfWriter;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 优先嵌入系统里的中文字体。只有完全找不到 CJK 字体时，才把非 ASCII 转成 \\uXXXX。
 */
public final class EmrPdf {

    private static final String[] FONT_CANDIDATES = {
            "C:/Windows/Fonts/simhei.ttf",
            "C:/Windows/Fonts/msyh.ttc,0",
            "C:/Windows/Fonts/simsun.ttc,0",
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc,0",
            "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc,0",
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.otf",
            "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
            "/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf",
            "/usr/share/fonts/truetype/droid/DroidSansFallback.ttf"
    };

    private EmrPdf() {
    }

    public static byte[] render(String title, List<String> lines) {
        Document document = new Document();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            PdfWriter.getInstance(document, out);
            document.open();
            FontChoice choice = font();
            document.add(new Paragraph(choice.embed() ? text(title, "EMR") : readable(text(title, "EMR")), choice.font()));
            if (lines != null) {
                for (String line : lines) {
                    String value = line == null ? "" : line;
                    document.add(new Paragraph(choice.embed() ? value : readable(value), choice.font()));
                }
            }
            document.close();
            return out.toByteArray();
        } catch (Exception ex) {
            throw new IllegalStateException("PDF 生成失败", ex);
        } finally {
            if (document.isOpen()) {
                document.close();
            }
        }
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static String readable(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch >= 32 && ch <= 126) {
                builder.append(ch);
            } else if (ch == '\n' || ch == '\t') {
                builder.append(' ');
            } else {
                builder.append(String.format("\\u%04x", (int) ch));
            }
        }
        return builder.toString();
    }

    private static FontChoice font() {
        for (String candidate : FONT_CANDIDATES) {
            String file = candidate.contains(",") ? candidate.substring(0, candidate.indexOf(',')) : candidate;
            if (!Files.isRegularFile(Path.of(file))) {
                continue;
            }
            try {
                BaseFont base = BaseFont.createFont(candidate, BaseFont.IDENTITY_H, BaseFont.EMBEDDED);
                return new FontChoice(new Font(base, 11), true);
            } catch (Exception ignored) {
                // 试下一个字体文件
            }
        }
        return new FontChoice(FontFactory.getFont(FontFactory.HELVETICA, 11), false);
    }

    private record FontChoice(Font font, boolean embed) {
    }
}
