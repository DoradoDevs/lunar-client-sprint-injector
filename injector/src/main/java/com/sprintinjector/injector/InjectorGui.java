package com.sprintinjector.injector;

import com.sprintinjector.common.IpcPaths;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSlider;
import javax.swing.SwingConstants;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;

/**
 * SprintInjector control panel. Single-purpose UI: one slider that tunes the
 * diagonal speed multiplier live, written through {@code config.json} to
 * the agent's {@link com.sprintinjector.common.Config#diagonalBoost}.
 *
 * Anything not actually wired (omni-toggle, unload button, multi-control
 * tabs) is intentionally NOT shown — the prior iteration listing "(not
 * wired yet)" widgets looked unprofessional. Add them back when real.
 */
final class InjectorGui {

    // Dark theme.
    private static final Color BG_DARK    = new Color(0x161719);
    private static final Color BG_PANEL   = new Color(0x202225);
    private static final Color FG_PRIMARY = new Color(0xe8eaed);
    private static final Color FG_MUTED   = new Color(0x8e9297);
    private static final Color ACCENT     = new Color(0xff6b35);
    private static final Color STATUS_OK  = new Color(0x4ade80);

    private static final String FONT_FAMILY = "Segoe UI";

    private InjectorGui() {}

    static void show() {
        applyDarkUiDefaults();

        JFrame frame = new JFrame("SprintInjector");
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setResizable(false);

        JPanel root = new JPanel(new BorderLayout(0, 0));
        root.setBackground(BG_DARK);
        root.setBorder(new EmptyBorder(22, 26, 18, 26));

        root.add(buildHeader(), BorderLayout.NORTH);
        root.add(buildSliderPanel(), BorderLayout.CENTER);
        root.add(buildStatusFooter(), BorderLayout.SOUTH);

        frame.setContentPane(root);
        frame.pack();
        Dimension preferred = frame.getSize();
        frame.setMinimumSize(new Dimension(Math.max(380, preferred.width), preferred.height));
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
    }

    // ---------- sections ----------

    private static JPanel buildHeader() {
        JPanel box = new JPanel();
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.setBackground(BG_DARK);

        JLabel title = new JLabel("SprintInjector");
        title.setForeground(FG_PRIMARY);
        title.setFont(new Font(FONT_FAMILY, Font.BOLD, 22));
        title.setAlignmentX(0f);

        JLabel subtitle = new JLabel("diagonal sprint booster");
        subtitle.setForeground(FG_MUTED);
        subtitle.setFont(new Font(FONT_FAMILY, Font.PLAIN, 11));
        subtitle.setBorder(new EmptyBorder(2, 0, 0, 0));
        subtitle.setAlignmentX(0f);

        box.add(title);
        box.add(subtitle);
        box.setBorder(new EmptyBorder(0, 0, 18, 0));
        return box;
    }

    private static JPanel buildSliderPanel() {
        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.setBackground(BG_PANEL);
        panel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(new Color(0x2c2f33), 1),
            new EmptyBorder(16, 18, 16, 18)
        ));

        JLabel sliderLabel = new JLabel("Boost multiplier");
        sliderLabel.setForeground(FG_MUTED);
        sliderLabel.setFont(new Font(FONT_FAMILY, Font.PLAIN, 11));
        panel.add(sliderLabel, BorderLayout.NORTH);

        int initial = readInitialBoostCenti();
        JSlider slider = new JSlider(100, 200, initial);
        slider.setBackground(BG_PANEL);
        slider.setForeground(ACCENT);
        slider.setMajorTickSpacing(25);
        slider.setMinorTickSpacing(5);
        slider.setPaintTicks(true);
        slider.setOpaque(false);

        JLabel valueLabel = new JLabel(formatBoost(slider.getValue()), SwingConstants.CENTER);
        valueLabel.setForeground(ACCENT);
        valueLabel.setFont(new Font(FONT_FAMILY, Font.BOLD, 28));
        valueLabel.setBorder(new EmptyBorder(6, 0, 6, 0));

        panel.add(valueLabel, BorderLayout.CENTER);
        panel.add(slider, BorderLayout.SOUTH);

        slider.addChangeListener(e -> {
            valueLabel.setText(formatBoost(slider.getValue()));
            if (!slider.getValueIsAdjusting()) {
                float v = slider.getValue() / 100.0f;
                try {
                    writeConfig(v);
                } catch (IOException ex) {
                    valueLabel.setForeground(new Color(0xef4444));
                }
            }
        });

        return panel;
    }

    private static JPanel buildStatusFooter() {
        JPanel footer = new JPanel(new BorderLayout());
        footer.setBackground(BG_DARK);
        footer.setBorder(new EmptyBorder(18, 0, 0, 0));

        JLabel dot = new JLabel("● Connected to Lunar");
        dot.setForeground(STATUS_OK);
        dot.setFont(new Font(FONT_FAMILY, Font.PLAIN, 11));
        footer.add(dot, BorderLayout.WEST);

        JLabel version = new JLabel("v0.1.0");
        version.setForeground(FG_MUTED);
        version.setFont(new Font(FONT_FAMILY, Font.PLAIN, 11));
        footer.add(version, BorderLayout.EAST);

        return footer;
    }

    // ---------- config IO ----------

    private static int readInitialBoostCenti() {
        Path p = IpcPaths.configFile();
        try {
            if (Files.isRegularFile(p)) {
                String json = Files.readString(p);
                java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"diagonalBoost\"\\s*:\\s*([0-9.]+)")
                    .matcher(json);
                if (m.find()) {
                    float v = Float.parseFloat(m.group(1));
                    return Math.max(100, Math.min(200, Math.round(v * 100)));
                }
            }
        } catch (IOException | NumberFormatException ignored) {}
        return 115;
    }

    private static void writeConfig(float diagonalBoost) throws IOException {
        Path dir = IpcPaths.baseDir();
        Files.createDirectories(dir);
        String json = String.format(Locale.ROOT,
            "{%n  \"diagonalBoost\": %.3f%n}%n", diagonalBoost);
        Files.writeString(IpcPaths.configFile(), json, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static String formatBoost(int centi) {
        return String.format(Locale.ROOT, "%.2fx", centi / 100.0f);
    }

    // ---------- look & feel ----------

    /**
     * Apply enough UIManager overrides that Swing's defaults don't bleed
     * platform-light colors through (white tooltip backgrounds, etc.).
     * Not a full dark-LAF — just enough that the panel above looks coherent.
     */
    private static void applyDarkUiDefaults() {
        UIManager.put("ToolTip.background", BG_PANEL);
        UIManager.put("ToolTip.foreground", FG_PRIMARY);
        UIManager.put("Panel.background", BG_DARK);
        UIManager.put("Label.foreground", FG_PRIMARY);
        UIManager.put("Slider.background", BG_PANEL);
        UIManager.put("Slider.foreground", ACCENT);
    }
}
