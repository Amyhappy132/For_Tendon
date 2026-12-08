package com.tendonai.backend;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** 读取 config.properties；命令行可指定其它配置文件路径。 */
public final class Config {
    private final Properties p = new Properties();
    private final Path file;

    public Config(String path) throws IOException {
        file = Path.of(path);
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
    }

    public String get(String key, String def) {
        return p.getProperty(key, def);
    }

    public int getInt(String key, int def) {
        try {
            return Integer.parseInt(get(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public boolean getBool(String key, boolean def) {
        return Boolean.parseBoolean(get(key, String.valueOf(def)));
    }

    public Path baseDir() {
        return file.toAbsolutePath().getParent();
    }
}
