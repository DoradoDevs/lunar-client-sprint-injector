package com.sprintinjector.common;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Obf <-> MCP mappings loader. Reads a joined.tsrg resource bundled under
 * /mappings/&lt;mcVersion&gt;/joined.tsrg.
 *
 * Stub for deliverable #2 — real parsing lands in deliverable #3 (spike) so
 * the verification log line can print resolved obf names before any
 * transformer runs.
 */
public final class Mappings {

    private final Map<String, String> mcpToObfClass = new HashMap<>();
    private final Map<String, String> obfToMcpClass = new HashMap<>();

    public static Mappings loadFromResource(String mcVersion) throws IOException {
        String path = "/mappings/" + mcVersion + "/joined.tsrg";
        try (InputStream in = Mappings.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("mappings resource not found: " + path);
            }
            return parse(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        }
    }

    static Mappings parse(BufferedReader reader) throws IOException {
        // TODO(spike-3): real tsrg parser. For now, return empty map so the
        // build compiles and a stub instance is available for tests.
        return new Mappings();
    }

    public String obfClassName(String mcpName) {
        return mcpToObfClass.getOrDefault(mcpName, mcpName);
    }

    public String mcpClassName(String obfName) {
        return obfToMcpClass.getOrDefault(obfName, obfName);
    }
}
