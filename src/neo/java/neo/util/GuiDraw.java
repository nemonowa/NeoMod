package neo.util;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** 画面の描画で共通に使う小さな補助 (音楽・サウンドブラウザ・コマンドヘルパー)。 */
public final class GuiDraw {
    /** インベントリのスロットと同じ、へこんだ枠の色。 */
    private static final int SLOT_DARK = 0xFF373737, SLOT_FILL = 0xFF8B8B8B, SLOT_LIGHT = 0xFFFFFFFF;

    private GuiDraw() {}

    /** 幅に収まらなければ、末尾を「…」にして切り詰める。null は空文字にする。 */
    public static String clip(Font font, String text, int maxWidth) {
        if (text == null) {
            return "";
        }
        if (font.width(text) <= maxWidth) {
            return text;
        }
        return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width("…"))) + "…";
    }

    /** スロットと同じ、へこんだ枠 (左上が暗く、右下が明るい) を塗る。 */
    public static void inset(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1) {
        g.fill(x0, y0, x1, y1, SLOT_FILL);
        g.fill(x0, y0, x1 - 1, y0 + 1, SLOT_DARK);
        g.fill(x0, y0, x0 + 1, y1 - 1, SLOT_DARK);
        g.fill(x0 + 1, y1 - 1, x1, y1, SLOT_LIGHT);
        g.fill(x1 - 1, y0 + 1, x1, y1, SLOT_LIGHT);
    }
}
