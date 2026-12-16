package io.github.boliunew.yinshi;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 原生录像用的水印，逐行照搬页面里的 mark()（经典 / 卡片 / 简约 / 文艺 四种样式），
 * 这样原生录的视频和 App 预览、照片上的水印长得一样。
 * 内容（标题、字段、地点、天气…）录像开始时由页面传进来，时间每帧现算（带秒）。
 */
class Watermark {
    private static final String[] WEEK = {"星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"};
    private final String style, title, note, place, wx, coord, name;
    private final List<String> fields = new ArrayList<>();
    private final float scale, alpha;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Typeface sans = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface sansMid = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface sansBold = Typeface.create("sans-serif", Typeface.BOLD);
    private final Typeface serif = Typeface.create(Typeface.SERIF, Typeface.NORMAL);
    private final Typeface serifBold = Typeface.create(Typeface.SERIF, Typeface.BOLD);

    Watermark(String json) {
        JSONObject j;
        try { j = new JSONObject(json == null ? "{}" : json); } catch (Exception e) { j = new JSONObject(); }
        style = j.optString("style", "classic");
        title = j.optString("title", "");
        note = j.optString("note", "");
        place = j.optString("place", "");
        wx = j.optString("wx", "");
        coord = j.optString("coord", "");
        name = j.optString("name", "");
        scale = (float) j.optDouble("scale", 1);
        alpha = (float) j.optDouble("alpha", 1);
        JSONArray f = j.optJSONArray("fields");
        if (f != null) for (int i = 0; i < f.length(); i++) { String s = f.optString(i, ""); if (!s.isEmpty()) fields.add(s); }
    }

    private static String p2(int n) { return n < 10 ? "0" + n : String.valueOf(n); }

    private void font(Typeface t, float size) { p.setTypeface(t); p.setTextSize(size); }

    private void shadow(float u) { p.setShadowLayer(u * .8f, 0, u * .15f, 0x8C000000); }

    private void noShadow() { p.clearShadowLayer(); }

    /** 和页面 wrap() 一样：按字切行，最多 3 行 */
    private List<String> wrap(String text, float max) {
        List<String> out = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            if (p.measureText(line + ch) > max && line.length() > 0) { out.add(line.toString()); line = new StringBuilder(ch); }
            else line.append(ch);
            i += Character.charCount(cp);
        }
        if (line.length() > 0) out.add(line.toString());
        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    private String first(String s, float max) { List<String> w = wrap(s, max); return w.isEmpty() ? "" : w.get(0); }

    /** 在 W×H 的「正向」画布上画水印 */
    void draw(Canvas c, int W, int H) {
        float m = Math.min(W, H) / 100f, u = m * scale, pad = 4 * m, maxW = W - pad * 2;
        Calendar k = Calendar.getInstance();
        String time = p2(k.get(Calendar.HOUR_OF_DAY)) + ":" + p2(k.get(Calendar.MINUTE)) + ":" + p2(k.get(Calendar.SECOND));
        String date = String.format(Locale.US, "%d.%s.%s", k.get(Calendar.YEAR), p2(k.get(Calendar.MONTH) + 1), p2(k.get(Calendar.DAY_OF_MONTH)));
        String week = WEEK[k.get(Calendar.DAY_OF_WEEK) - 1];
        String plc = place.isEmpty() ? "未定位" : place;

        List<String> sub = new ArrayList<>(fields);
        if (!note.isEmpty()) sub.add("📝 " + note);
        sub.add("📍 " + plc);
        if (!wx.isEmpty()) sub.add(wx);
        String cn = (coord + (name.isEmpty() ? "" : (coord.isEmpty() ? "" : "  ") + "👤 " + name)).trim();
        if (!cn.isEmpty()) sub.add(cn);

        p.setAlpha(255);
        int a = Math.round(255 * Math.max(0.2f, Math.min(1f, alpha)));
        c.saveLayerAlpha(0, 0, W, H, a);
        p.setTextAlign(Paint.Align.LEFT);
        p.setStyle(Paint.Style.FILL);

        switch (style) {
            case "card": {
                font(sans, 3.1f * u);
                List<String> lines = new ArrayList<>();
                for (String s : sub) lines.addAll(wrap(s, maxW * .78f - 6 * u));
                boolean t = !title.isEmpty();
                float ch = (13 + lines.size() * 4.3f + (t ? 5 : 0)) * u, cw = Math.min(maxW, 70 * u), x = pad, y = H - pad - ch;
                noShadow();
                p.setColor(Color.argb(235, 255, 253, 247));
                c.drawRoundRect(new RectF(x, y, x + cw, y + ch), 2.4f * u, 2.4f * u, p);
                p.setColor(0xFF2F4A3A);
                c.drawRect(x, y, x + cw, y + (t ? 5 : 1.2f) * u, p);
                float yy = y + (t ? 5 : 1.2f) * u;
                if (t) { p.setColor(Color.WHITE); font(sansMid, 3 * u); c.drawText(title, x + 3 * u, y + 3.6f * u, p); }
                p.setColor(0xFF2B2A26); font(sansBold, 7.5f * u); c.drawText(time, x + 3 * u, yy + 8 * u, p);
                float tw = p.measureText(time);
                font(sans, 3 * u); p.setColor(0xFF6F6B5E); c.drawText(date + "  " + week, x + 5 * u + tw, yy + 8 * u, p);
                p.setColor(0xFF2B2A26); font(sans, 3.1f * u); yy += 13 * u;
                for (String l : lines) { c.drawText(l, x + 3 * u, yy, p); yy += 4.3f * u; }
                break;
            }
            case "line": {
                StringBuilder sb = new StringBuilder(date + " " + time);
                if (!title.isEmpty()) sb.append("  ·  ").append(title);
                for (String f : fields) sb.append("  ·  ").append(f);
                if (!note.isEmpty()) sb.append("  ·  ").append(note);
                sb.append("  ·  ").append(plc);
                if (!wx.isEmpty()) sb.append("  ·  ").append(wx);
                font(sans, 2.8f * u);
                List<String> ls = wrap(sb.toString(), maxW - 4 * u);
                float h = (ls.size() * 3.8f + 2.4f) * u;
                noShadow();
                p.setColor(Color.argb(115, 0, 0, 0));
                c.drawRect(0, H - h, W, H, p);
                p.setColor(Color.WHITE);
                float y = H - h + 3.6f * u;
                for (String l : ls) { c.drawText(l, pad, y, p); y += 3.8f * u; }
                break;
            }
            case "poem": {
                shadow(u);
                p.setColor(0xFFFFFDF2);
                p.setTextAlign(Paint.Align.RIGHT);
                int n = sub.size();
                font(serifBold, 11 * u); c.drawText(time, W - pad, H - pad - (n * 4.2f + 7) * u, p);
                font(serif, 3.4f * u);
                c.drawText(date + " · " + week + (title.isEmpty() ? "" : " · " + title), W - pad, H - pad - (n * 4.2f + 1.6f) * u, p);
                font(serif, 3 * u);
                float y = H - pad - (n - 1) * 4.2f * u;
                for (String s : sub) { c.drawText(first(s, maxW), W - pad, y, p); y += 4.2f * u; }
                p.setTextAlign(Paint.Align.LEFT);
                noShadow();
                break;
            }
            default: { // classic 经典
                font(sansBold, 9 * u); shadow(u);
                float y0 = H - pad - (sub.size() * 4.4f * u) - 3 * u;
                p.setColor(Color.WHITE); c.drawText(time, pad, y0, p);
                float tw = p.measureText(time);
                noShadow(); p.setColor(0xFFF2C230);
                c.drawRect(pad + tw + 2 * u, y0 - 8.2f * u, pad + tw + 2.7f * u, y0 + .4f * u, p);
                shadow(u); p.setColor(Color.WHITE);
                font(sansMid, 3.4f * u); c.drawText(date, pad + tw + 4.2f * u, y0 - 4.6f * u, p);
                font(sans, 3.1f * u); c.drawText(week, pad + tw + 4.2f * u, y0 - .3f * u, p);
                if (!title.isEmpty()) {
                    font(sansMid, 3 * u);
                    float w = p.measureText(title) + 3 * u;
                    noShadow(); p.setColor(0xFFF2C230);
                    c.drawRect(pad, y0 - 15 * u, pad + w, y0 - 10.4f * u, p);
                    p.setColor(0xFF2B2A26); c.drawText(title, pad + 1.5f * u, y0 - 11.6f * u, p);
                }
                shadow(u); p.setColor(Color.WHITE); font(sans, 3.2f * u);
                float y = y0 + 5 * u;
                for (String s : sub) { c.drawText(first(s, maxW), pad, y, p); y += 4.4f * u; }
                noShadow();
            }
        }
        c.restore();
    }
}
