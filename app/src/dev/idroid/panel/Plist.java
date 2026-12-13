// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The property lists the IPA signer (MachOSign) reads and writes: an app's Info.plist, binary or
 * XML, and code signatures' entitlements, written back as XML and as the DER form iOS reads
 * them in. Values are Java objects: Map (in the file's order), List, String, Boolean, Long,
 * Double, byte[] (data) and Date (kept as its text, a String in a Date wrapper).
 * Plain Java, so it runs on a computer too.
 */
final class Plist {
    private Plist() { }

    /** A plist date, as its ISO 8601 text. */
    static final class Date {
        final String text;
        Date(String text) { this.text = text; }
    }

    /** The plist in either format; an exception says what is wrong with it. */
    static Object parse(byte[] b) {
        if (b.length >= 8 && new String(b, 0, 8, StandardCharsets.US_ASCII).equals("bplist00")) return new Binary(b).top();
        return new Xml(new String(b, StandardCharsets.UTF_8)).top();
    }

    // ---- XML ----

    private static final class Xml {
        final String s;
        int at;

        Xml(String s) { this.s = s; }

        Object top() {
            skipProlog();
            String tag = tag();
            if (!tag.startsWith("plist")) throw new IllegalArgumentException("no <plist>");
            if (tag.endsWith("/")) return null;
            Object v = value(tag());
            String end = tag();
            if (!end.equals("/plist")) throw new IllegalArgumentException("no </plist>");
            return v;
        }

        void skipProlog() {
            while (true) {
                skipSpace();
                if (s.startsWith("<?", at)) at = need("?>", at) + 2;
                else if (s.startsWith("<!--", at)) at = need("-->", at) + 3;
                else if (s.startsWith("<!", at)) at = need(">", at) + 1;
                else return;
            }
        }

        int need(String what, int from) {
            int i = s.indexOf(what, from);
            if (i < 0) throw new IllegalArgumentException("cut short");
            return i;
        }

        void skipSpace() {
            while (at < s.length() && Character.isWhitespace(s.charAt(at))) at++;
        }

        /** The next tag's text between < and > (comments skipped), trimmed. */
        String tag() {
            while (true) {
                skipSpace();
                if (s.startsWith("<!--", at)) { at = need("-->", at) + 3; continue; }
                if (at >= s.length() || s.charAt(at) != '<') throw new IllegalArgumentException("text where a tag belongs at " + at);
                int end = need(">", at);
                String t = s.substring(at + 1, end).trim();
                at = end + 1;
                return t;
            }
        }

        /** The text up to the closing tag </name>, entities decoded. */
        String text(String name) {
            int end = need("</" + name, at);
            String t = s.substring(at, end);
            at = need(">", end) + 1;
            return unescape(t);
        }

        Object value(String tag) {
            boolean empty = tag.endsWith("/");
            String name = empty ? tag.substring(0, tag.length() - 1).trim() : tag;
            switch (name) {
                case "true": if (!empty) text(name); return Boolean.TRUE;
                case "false": if (!empty) text(name); return Boolean.FALSE;
                case "string": return empty ? "" : text(name);
                case "integer": return Long.parseLong(text(name).trim());
                case "real": return Double.parseDouble(text(name).trim());
                case "data": return empty ? new byte[0] : Base64.getMimeDecoder().decode(text(name).trim());
                case "date": return new Date(empty ? "" : text(name).trim());
                case "array": {
                    List<Object> l = new ArrayList<>();
                    if (empty) return l;
                    for (String t; !(t = tag()).equals("/array"); ) l.add(value(t));
                    return l;
                }
                case "dict": {
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (empty) return m;
                    for (String t; !(t = tag()).equals("/dict"); ) {
                        if (!t.equals("key")) throw new IllegalArgumentException("<" + t + "> where a key belongs");
                        String k = text("key");
                        m.put(k, value(tag()));
                    }
                    return m;
                }
                default: throw new IllegalArgumentException("unknown <" + name + ">");
            }
        }

        static String unescape(String t) {
            if (t.indexOf('&') < 0) return t;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                int semi = c == '&' ? t.indexOf(';', i) : -1;
                if (semi < 0) { b.append(c); continue; }
                String e = t.substring(i + 1, semi);
                if (e.equals("amp")) b.append('&');
                else if (e.equals("lt")) b.append('<');
                else if (e.equals("gt")) b.append('>');
                else if (e.equals("quot")) b.append('"');
                else if (e.equals("apos")) b.append('\'');
                else if (e.startsWith("#x")) b.appendCodePoint(Integer.parseInt(e.substring(2), 16));
                else if (e.startsWith("#")) b.appendCodePoint(Integer.parseInt(e.substring(1)));
                else { b.append(c); continue; }
                i = semi;
            }
            return b.toString();
        }
    }

    /** The plist as Apple's XML (tabs, as codesign writes entitlements). */
    static String xml(Object v) {
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n");
        xml(b, v, 0);
        return b.append("</plist>\n").toString();
    }

    private static void xml(StringBuilder b, Object v, int depth) {
        for (int i = 0; i < depth; i++) b.append('\t');
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) { b.append("<dict/>\n"); return; }
            b.append("<dict>\n");
            for (Map.Entry<?, ?> e : m.entrySet()) {
                for (int i = 0; i <= depth; i++) b.append('\t');
                b.append("<key>").append(escape(String.valueOf(e.getKey()))).append("</key>\n");
                xml(b, e.getValue(), depth + 1);
            }
            for (int i = 0; i < depth; i++) b.append('\t');
            b.append("</dict>\n");
        } else if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (l.isEmpty()) { b.append("<array/>\n"); return; }
            b.append("<array>\n");
            for (Object o : l) xml(b, o, depth + 1);
            for (int i = 0; i < depth; i++) b.append('\t');
            b.append("</array>\n");
        } else if (v instanceof Boolean) {
            b.append((Boolean) v ? "<true/>\n" : "<false/>\n");
        } else if (v instanceof Long || v instanceof Integer) {
            b.append("<integer>").append(v).append("</integer>\n");
        } else if (v instanceof Double) {
            b.append("<real>").append(v).append("</real>\n");
        } else if (v instanceof byte[]) {
            b.append("<data>").append(Base64.getEncoder().encodeToString((byte[]) v)).append("</data>\n");
        } else if (v instanceof Date) {
            b.append("<date>").append(escape(((Date) v).text)).append("</date>\n");
        } else {
            b.append("<string>").append(escape(String.valueOf(v))).append("</string>\n");
        }
    }

    private static String escape(String t) {
        return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---- DER ----

    /**
     * The entitlements in the DER form of code signatures (the 0xfade7172 blob):
     * [APPLICATION 16] { INTEGER 1, dictionary }, a dictionary being [CONTEXT 16] holding a
     * SEQUENCE { UTF8String key, value } a key in key order, an array a SEQUENCE, a string a
     * UTF8String, a boolean a BOOLEAN, a number an INTEGER. Null for what that form has no
     * place for (data, dates, real numbers).
     */
    static byte[] der(Map<String, Object> entitlements) {
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(new byte[] {0x02, 0x01, 0x01}, 0, 3);
            byte[] dict = derValue(entitlements);
            body.write(dict, 0, dict.length);
            return derTlv(0x70, body.toByteArray());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] derValue(Object v) {
        if (v instanceof Map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) sorted.put(String.valueOf(e.getKey()), e.getValue());
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                ByteArrayOutputStream pair = new ByteArrayOutputStream();
                byte[] k = derTlv(0x0c, e.getKey().getBytes(StandardCharsets.UTF_8)), val = derValue(e.getValue());
                pair.write(k, 0, k.length);
                pair.write(val, 0, val.length);
                byte[] seq = derTlv(0x30, pair.toByteArray());
                b.write(seq, 0, seq.length);
            }
            return derTlv(0xb0, b.toByteArray());
        }
        if (v instanceof List) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            for (Object o : (List<?>) v) {
                byte[] e = derValue(o);
                b.write(e, 0, e.length);
            }
            return derTlv(0x30, b.toByteArray());
        }
        if (v instanceof Boolean) return new byte[] {0x01, 0x01, (byte) ((Boolean) v ? 0xff : 0x00)};
        if (v instanceof String) return derTlv(0x0c, ((String) v).getBytes(StandardCharsets.UTF_8));
        if (v instanceof Long || v instanceof Integer) {
            return derTlv(0x02, java.math.BigInteger.valueOf(((Number) v).longValue()).toByteArray());
        }
        throw new IllegalArgumentException("no DER form for " + (v == null ? "null" : v.getClass().getSimpleName()));
    }

    private static byte[] derTlv(int tag, byte[] content) {
        int n = content.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream(n + 6);
        b.write(tag);
        if (n < 0x80) {
            b.write(n);
        } else {
            int bytes = n > 0xffffff ? 4 : n > 0xffff ? 3 : n > 0xff ? 2 : 1;
            b.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) b.write(n >>> (8 * i));
        }
        b.write(content, 0, n);
        return b.toByteArray();
    }

    // ---- binary ----

    private static final class Binary {
        final byte[] b;
        final int offSize, refSize;
        final long count, top, table;

        Binary(byte[] b) {
            this.b = b;
            if (b.length < 40) throw new IllegalArgumentException("cut short");
            int t = b.length - 32;
            offSize = b[t + 6] & 0xff;
            refSize = b[t + 7] & 0xff;
            count = uint(t + 8, 8);
            top = uint(t + 16, 8);
            table = uint(t + 24, 8);
            if (offSize < 1 || offSize > 8 || refSize < 1 || refSize > 8 || count > b.length || top >= count
                    || table + count * offSize > t) throw new IllegalArgumentException("bad trailer");
        }

        long uint(long at, int n) {
            if (at < 0 || at + n > b.length) throw new IllegalArgumentException("cut short");
            long v = 0;
            for (int i = 0; i < n; i++) v = v << 8 | (b[(int) at + i] & 0xff);
            return v;
        }

        Object top() { return object(top, 0); }

        Object object(long ref, int depth) {
            if (ref >= count || depth > 64) throw new IllegalArgumentException("bad reference");
            int at = (int) uint(table + ref * offSize, offSize);
            if (at >= b.length) throw new IllegalArgumentException("bad offset");
            int marker = b[at] & 0xff, hi = marker >> 4, lo = marker & 0xf;
            int[] len = {lo, at + 1};
            switch (hi) {
                case 0x0: return lo == 0x9 ? Boolean.TRUE : lo == 0x8 ? Boolean.FALSE : null;
                case 0x1: return uint(at + 1, 1 << lo);
                case 0x2: {
                    long bits = uint(at + 1, 1 << lo);
                    return lo == 2 ? (double) Float.intBitsToFloat((int) bits) : Double.longBitsToDouble(bits);
                }
                case 0x3: {  // seconds since 2001-01-01
                    double secs = Double.longBitsToDouble(uint(at + 1, 8));
                    return new Date(java.time.Instant.ofEpochSecond(978307200L + (long) Math.floor(secs)).toString());
                }
                case 0x4: { length(len); return copy(len[1], len[0]); }
                case 0x5: { length(len); return new String(b, len[1], check(len[1], len[0]), StandardCharsets.US_ASCII); }
                case 0x6: { length(len); return new String(b, len[1], check(len[1], len[0] * 2), StandardCharsets.UTF_16BE); }
                case 0x8: return uint(at + 1, lo + 1);
                case 0xA: {
                    length(len);
                    List<Object> l = new ArrayList<>();
                    for (int i = 0; i < len[0]; i++) l.add(object(uint(len[1] + (long) i * refSize, refSize), depth + 1));
                    return l;
                }
                case 0xD: {
                    length(len);
                    Map<String, Object> m = new LinkedHashMap<>();
                    long values = len[1] + (long) len[0] * refSize;
                    for (int i = 0; i < len[0]; i++) {
                        Object k = object(uint(len[1] + (long) i * refSize, refSize), depth + 1);
                        m.put(String.valueOf(k), object(uint(values + (long) i * refSize, refSize), depth + 1));
                    }
                    return m;
                }
                default: return null;
            }
        }

        /** len = {marker's low nibble, where the contents start}: the count, from an int after the marker for 0xf. */
        void length(int[] len) {
            if (len[0] != 0xf) return;
            int at = len[1], m = b[at] & 0xff;
            if (m >> 4 != 1) throw new IllegalArgumentException("bad length");
            int n = 1 << (m & 0xf);
            long v = uint(at + 1, n);
            if (v > b.length) throw new IllegalArgumentException("bad length");
            len[0] = (int) v;
            len[1] = at + 1 + n;
        }

        int check(int at, int n) {
            if (n < 0 || at + n > b.length) throw new IllegalArgumentException("cut short");
            return n;
        }

        byte[] copy(int at, int n) {
            byte[] r = new byte[check(at, n)];
            System.arraycopy(b, at, r, 0, n);
            return r;
        }
    }

    /** The map's string value for a key, or null. */
    static String string(Object dict, String key) {
        if (!(dict instanceof Map)) return null;
        Object v = ((Map<?, ?>) dict).get(key);
        return v instanceof String ? (String) v : null;
    }
}
