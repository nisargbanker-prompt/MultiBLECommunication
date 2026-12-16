package com.prompt.multiblecommunication;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class FileStorageManager {
    private static final int MAC_ADDRESS_LENGTH = 17;

    private final Context appContext;
    private final Object lock = new Object();
    private final Map<String, String> macCache = new LinkedHashMap<>();
    private boolean macCacheLoaded = false;

    public FileStorageManager(Context context) {
        Context applicationContext = context != null ? context.getApplicationContext() : null;
        this.appContext = applicationContext != null ? applicationContext : context;
    }

    // Method to save data to a file
    public void saveToFile(String filename, String data) throws IOException {
        synchronized (lock) {
            try (FileOutputStream fos = appContext.openFileOutput(filename, Context.MODE_PRIVATE);
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
                writer.write(data != null ? data : "");
            }
            if (Utils.INSTANCE.getFileName().equals(filename)) {
                invalidateCacheLocked();
            }
        }
    }

    // Method to read data from a file
    public String readFromFile(String filename) throws IOException {
        synchronized (lock) {
            return readFromFileLocked(filename);
        }
    }

    public String isMacContainsInStorage(String macAddress) throws IOException {
        if (macAddress == null || macAddress.isEmpty()) {
            return "";
        }
        String normalizedMac = macAddress.trim().toUpperCase(Locale.US);
        synchronized (lock) {
            ensureMacCacheLoadedLocked();
            String cachedLine = macCache.get(normalizedMac);
            if (cachedLine != null) {
                return cachedLine;
            }
            // Fallback substring check for any legacy non-standard lines
            for (String line : macCache.values()) {
                if (line.toUpperCase(Locale.US).contains(normalizedMac)) {
                    return line;
                }
            }
            return "";
        }
    }

    // Update data in a file
    public void updateFile(String filename, String newData) throws IOException {
        if (newData == null || newData.isEmpty()) {
            return;
        }
        synchronized (lock) {
            File file = new File(appContext.getFilesDir(), filename);
            if (!file.exists()) {
                writeLinesLocked(filename, java.util.Collections.singletonList(newData));
                if (Utils.INSTANCE.getFileName().equals(filename)) {
                    invalidateCacheLocked();
                }
                return;
            }

            List<String> lines = readLinesLocked(filename);
            String keyPrefix = extractKeyPrefix(newData);
            int targetIndex = -1;
            if (!keyPrefix.isEmpty()) {
                String normalizedKey = keyPrefix.toUpperCase(Locale.US);
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).toUpperCase(Locale.US).contains(normalizedKey)) {
                        targetIndex = i;
                        break;
                    }
                }
            }

            if (targetIndex >= 0) {
                lines.set(targetIndex, newData);
            } else {
                lines.add(newData);
            }

            writeLinesLocked(filename, lines);
            if (Utils.INSTANCE.getFileName().equals(filename)) {
                invalidateCacheLocked();
            }
        }
    }

    public int getLineNumber(String text, String targetLine) {
        if (text == null || targetLine == null || targetLine.isEmpty()) {
            return -1;
        }
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(targetLine)) {
                return i;
            }
        }
        return -1;
    }

    // Replace a specific line in a file
    public void replaceLineInFile(String filename, int lineNumber, String newLine) throws IOException {
        synchronized (lock) {
            File file = new File(appContext.getFilesDir(), filename);
            if (!file.exists()) {
                throw new IOException("File does not exist.");
            }

            List<String> lines = readLinesLocked(filename);
            if (lineNumber >= 0 && lineNumber < lines.size()) {
                lines.set(lineNumber, newLine != null ? newLine : "");
            } else {
                throw new IndexOutOfBoundsException("Invalid line number: " + lineNumber);
            }

            writeLinesLocked(filename, lines);
            if (Utils.INSTANCE.getFileName().equals(filename)) {
                invalidateCacheLocked();
            }
        }
    }

    // Method to delete a file
    public boolean deleteFile(String filename) {
        synchronized (lock) {
            if (Utils.INSTANCE.getFileName().equals(filename)) {
                invalidateCacheLocked();
            }
            return appContext.deleteFile(filename);
        }
    }

    private void ensureMacCacheLoadedLocked() throws IOException {
        if (macCacheLoaded) {
            return;
        }
        macCache.clear();
        String defaultFile = Utils.INSTANCE.getFileName();
        File file = new File(appContext.getFilesDir(), defaultFile);
        if (file.exists()) {
            List<String> lines = readLinesLocked(defaultFile);
            for (String line : lines) {
                if (line.isEmpty()) continue;
                String key = extractKeyPrefix(line).toUpperCase(Locale.US);
                if (!key.isEmpty()) {
                    macCache.put(key, line);
                }
            }
        }
        macCacheLoaded = true;
    }

    private void invalidateCacheLocked() {
        macCache.clear();
        macCacheLoaded = false;
    }

    private String readFromFileLocked(String filename) throws IOException {
        StringBuilder stringBuilder = new StringBuilder();
        try (FileInputStream fis = appContext.openFileInput(filename);
             BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                stringBuilder.append(line).append('\n');
            }
        }
        return stringBuilder.toString().trim();
    }

    private List<String> readLinesLocked(String filename) throws IOException {
        List<String> lines = new ArrayList<>();
        try (FileInputStream fis = appContext.openFileInput(filename);
             BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) {
                    lines.add(line);
                }
            }
        }
        return lines;
    }

    private void writeLinesLocked(String filename, List<String> lines) throws IOException {
        try (FileOutputStream fos = appContext.openFileOutput(filename, Context.MODE_PRIVATE);
             BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
        }
    }

    private static String extractKeyPrefix(String line) {
        int commaIndex = line.indexOf(',');
        if (commaIndex > 0) {
            return line.substring(0, commaIndex).trim();
        }
        if (line.length() >= MAC_ADDRESS_LENGTH) {
            return line.substring(0, MAC_ADDRESS_LENGTH).trim();
        }
        return line.trim();
    }
}
