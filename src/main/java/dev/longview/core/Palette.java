package dev.longview.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Append-only, persistent mapping between names (block states, biomes) and the small integer ids
 * stored in tiles. Ids are never reused, so tiles written by older sessions stay valid even when
 * mods are added or removed; unknown names simply resolve to nothing on load.
 */
public final class Palette {
    private final Path file;
    private final List<String> names = new ArrayList<>();
    private final Map<String, Integer> ids = new HashMap<>();
    private final int maxId;
    private int persisted;

    public Palette(Path file, String zeroName, int maxId) throws IOException {
        this.file = file;
        this.maxId = maxId;
        if (Files.exists(file)) {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isEmpty()) {
                    ids.putIfAbsent(line, names.size());
                    names.add(line);
                }
            }
        }
        if (names.isEmpty()) {
            names.add(zeroName);
            ids.put(zeroName, 0);
        } else {
            persisted = names.size();
        }
    }

    public synchronized int size() {
        return names.size();
    }

    public synchronized String name(int id) {
        return id >= 0 && id < names.size() ? names.get(id) : null;
    }

    /** Returns the id for a name, assigning a new one if needed; -1 if the palette is full. */
    public synchronized int idOf(String name) {
        Integer id = ids.get(name);
        if (id != null) {
            return id;
        }
        if (names.size() > maxId) {
            return -1;
        }
        names.add(name);
        ids.put(name, names.size() - 1);
        return names.size() - 1;
    }

    /** Appends names assigned since the last save. Must happen before tiles using them are written. */
    public synchronized void save() throws IOException {
        if (persisted == names.size()) {
            return;
        }
        Files.createDirectories(file.getParent());
        StringBuilder sb = new StringBuilder();
        for (int i = persisted; i < names.size(); i++) {
            sb.append(names.get(i)).append('\n');
        }
        Files.writeString(file, sb, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        persisted = names.size();
    }
}
