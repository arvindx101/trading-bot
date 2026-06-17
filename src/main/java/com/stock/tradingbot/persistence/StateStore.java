package com.stock.tradingbot.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Reads/writes the bot's JSON and text state files — the Java equivalent of the small
 * {@code _load_json}/{@code _save_json}/{@code read_text}/{@code write_text} helpers spread
 * across the Python modules. JSON is written pretty-printed (2-space indent) to match the
 * Python {@code json.dump(..., indent=2)} output so files stay diff-compatible.
 */
@Component
public class StateStore {

    private final ObjectMapper mapper;

    public StateStore(ObjectMapper mapper) {
        // Copy so enabling pretty-print here doesn't affect other ObjectMapper users.
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
    }

    /** Read JSON into a concrete type, returning {@code dflt} if the file is missing. */
    public <T> T readJson(Path path, Class<T> type, Supplier<T> dflt) {
        if (!Files.exists(path)) {
            return dflt.get();
        }
        try {
            return mapper.readValue(Files.readAllBytes(path), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read JSON: " + path, e);
        }
    }

    /** Read JSON into a generic type (e.g. {@code Map<String,Object>}), with a default. */
    public <T> T readJson(Path path, TypeReference<T> type, Supplier<T> dflt) {
        if (!Files.exists(path)) {
            return dflt.get();
        }
        try {
            return mapper.readValue(Files.readAllBytes(path), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read JSON: " + path, e);
        }
    }

    /** Write a value as pretty-printed JSON, creating parent directories as needed. */
    public void writeJson(Path path, Object value) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            mapper.writeValue(path.toFile(), value);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write JSON: " + path, e);
        }
    }

    /** Read non-blank, trimmed lines from a text file (e.g. tickers / watch list). */
    public List<String> readLines(Path path) {
        if (!Files.exists(path)) {
            return List.of();
        }
        try {
            return Files.readAllLines(path).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read lines: " + path, e);
        }
    }

    /** Write one item per line. */
    public void writeLines(Path path, List<String> lines) {
        writeText(path, String.join("\n", lines));
    }

    public String readText(Path path, String dflt) {
        if (!Files.exists(path)) {
            return dflt;
        }
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read text: " + path, e);
        }
    }

    public void writeText(Path path, String text) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, text);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write text: " + path, e);
        }
    }

    public boolean exists(Path path) {
        return Files.exists(path);
    }
}
