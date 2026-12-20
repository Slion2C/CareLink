package com.carelink.inpatient.application.emr;

import com.carelink.inpatient.application.config.ConfigJson;
import com.carelink.inpatient.application.emr.EmrModels.EmrDiffChange;
import com.carelink.inpatient.application.emr.EmrModels.SectionInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class EmrDocuments {

    private EmrDocuments() {
    }

    record Section(String code, String title, String content, JsonNode fields) {
    }

    record Stored(String json, String hash, String plain, String diffJson) {
    }

    static Stored initial(ObjectMapper mapper, JsonNode defaultContent) {
        List<SectionInput> sections = new ArrayList<>();
        JsonNode source = defaultContent == null ? null : defaultContent.get("sections");
        if (source != null && source.isArray()) {
            for (JsonNode node : source) {
                sections.add(toInput(node));
            }
        }
        return store(mapper, sections, null);
    }

    static Stored store(ObjectMapper mapper, List<SectionInput> sections, String previousJson) {
        List<Section> current = normalize(sections);
        String json = write(mapper, current);
        String diffJson = previousJson == null
                ? null
                : ConfigJson.write(mapper, mapper.valueToTree(diff(read(mapper, previousJson), current)));
        return new Stored(json, sha256(json), plain(current), diffJson);
    }

    static Stored replace(ObjectMapper mapper, String raw, String sectionCode, String wrong, String fix) {
        List<Section> current = read(mapper, raw);
        boolean found = false;
        List<SectionInput> next = new ArrayList<>();
        for (Section section : current) {
            String content = section.content() == null ? "" : section.content();
            if (!found && Objects.equals(section.code(), sectionCode) && content.contains(wrong)) {
                content = content.substring(0, content.indexOf(wrong)) + fix + content.substring(content.indexOf(wrong) + wrong.length());
                found = true;
            }
            next.add(new SectionInput(section.code(), section.title(), content, section.fields()));
        }
        if (!found) {
            return null;
        }
        return store(mapper, next, raw);
    }

    static List<Section> read(ObjectMapper mapper, String raw) {
        JsonNode root = ConfigJson.read(mapper, raw);
        List<Section> sections = new ArrayList<>();
        JsonNode array = root == null ? null : root.get("sections");
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                SectionInput input = toInput(node);
                sections.add(new Section(input.code(), input.title(), input.content(), input.fields()));
            }
        }
        return List.copyOf(sections);
    }

    static List<EmrDiffChange> diff(List<Section> from, List<Section> to) {
        Map<String, Section> left = index(from);
        Map<String, Section> right = index(to);
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        codes.addAll(left.keySet());
        codes.addAll(right.keySet());
        List<EmrDiffChange> changes = new ArrayList<>();
        for (String code : codes) {
            Section before = left.get(code);
            Section after = right.get(code);
            if (before == null) {
                changes.add(change("ADD", code, null, null, textNode(after.content())));
                diffFields(changes, code, null, after.fields());
                continue;
            }
            if (after == null) {
                changes.add(change("REMOVE", code, null, textNode(before.content()), null));
                diffFields(changes, code, before.fields(), null);
                continue;
            }
            if (!Objects.equals(before.title(), after.title()) || !Objects.equals(before.content(), after.content())) {
                changes.add(change("UPDATE", code, null, textNode(before.content()), textNode(after.content())));
            }
            diffFields(changes, code, before.fields(), after.fields());
        }
        return List.copyOf(changes);
    }

    static String sha256(String text) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    static String contentOf(List<Section> sections, String code) {
        for (Section section : sections) {
            if (Objects.equals(code, section.code())) {
                return section.content() == null ? "" : section.content();
            }
        }
        return "";
    }

    private static void diffFields(List<EmrDiffChange> changes, String code, JsonNode before, JsonNode after) {
        Map<String, JsonNode> left = fieldValues(before);
        Map<String, JsonNode> right = fieldValues(after);
        LinkedHashSet<String> names = new LinkedHashSet<>();
        names.addAll(left.keySet());
        names.addAll(right.keySet());
        for (String name : names) {
            JsonNode oldValue = left.get(name);
            JsonNode newValue = right.get(name);
            if (oldValue == null) {
                changes.add(change("ADD", code, name, null, newValue));
            } else if (newValue == null) {
                changes.add(change("REMOVE", code, name, oldValue, null));
            } else if (!oldValue.equals(newValue)) {
                changes.add(change("UPDATE", code, name, oldValue, newValue));
            }
        }
    }

    private static Map<String, JsonNode> fieldValues(JsonNode fields) {
        Map<String, JsonNode> values = new LinkedHashMap<>();
        if (fields != null && fields.isObject()) {
            fields.fieldNames().forEachRemaining(name -> {
                JsonNode value = fields.get(name);
                if (present(value)) {
                    values.put(name, value);
                }
            });
        }
        return values;
    }

    private static boolean present(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return false;
        }
        return !value.isTextual() || !value.asText().isBlank();
    }

    private static JsonNode textNode(String value) {
        return JsonNodeFactory.instance.textNode(value == null ? "" : value);
    }

    private static Map<String, Section> index(List<Section> sections) {
        Map<String, Section> indexed = new LinkedHashMap<>();
        for (Section section : sections) {
            indexed.putIfAbsent(section.code(), section);
        }
        return indexed;
    }

    private static List<Section> normalize(List<SectionInput> sections) {
        List<Section> normalized = new ArrayList<>();
        if (sections == null) {
            return normalized;
        }
        for (SectionInput section : sections) {
            JsonNode fields = section.fields() == null || section.fields().isNull() ? null : section.fields();
            normalized.add(new Section(
                    section.code() == null ? "" : section.code().trim(),
                    section.title() == null ? "" : section.title(),
                    section.content() == null ? "" : section.content(),
                    fields
            ));
        }
        return normalized;
    }

    private static String write(ObjectMapper mapper, List<Section> sections) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode array = root.putArray("sections");
        for (Section section : sections) {
            ObjectNode node = array.addObject();
            node.put("code", section.code());
            node.put("title", section.title());
            node.put("content", section.content());
            if (section.fields() != null && section.fields().isObject()) {
                node.set("fields", section.fields());
            } else {
                node.set("fields", mapper.createObjectNode());
            }
        }
        String json = ConfigJson.write(mapper, root);
        if (json == null) {
            throw new IllegalStateException("病历正文不能为空");
        }
        return json;
    }

    private static String plain(List<Section> sections) {
        StringBuilder builder = new StringBuilder();
        for (Section section : sections) {
            if (!builder.isEmpty()) {
                builder.append('\n');
            }
            builder.append(section.content() == null ? "" : section.content());
        }
        return builder.toString();
    }

    private static SectionInput toInput(JsonNode node) {
        JsonNode fields = node.get("fields");
        return new SectionInput(
                node.path("code").asText(""),
                node.path("title").asText(""),
                node.path("content").asText(""),
                fields == null || fields.isNull() ? null : fields
        );
    }

    private static EmrDiffChange change(
            String type,
            String sectionCode,
            String fieldCode,
            JsonNode before,
            JsonNode after
    ) {
        return new EmrDiffChange(sectionCode, fieldCode, type, before, after, null);
    }
}
