package com.yinetsu.studio.patch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minimal reader for Android binary XML (AXML).
 *
 * The patcher needs two facts from the target manifest: the package name and
 * the launcher activity, so the payload can be hooked into the activity the
 * user actually launches. Nothing is written back, the original manifest stays
 * untouched inside the patched APK.
 */
public final class AxmlReader {
    private static final int CHUNK_STRING_POOL = 0x0001;
    private static final int CHUNK_XML = 0x0003;
    private static final int CHUNK_START_ELEMENT = 0x0102;
    private static final int CHUNK_END_ELEMENT = 0x0103;
    private static final int CHUNK_START_NAMESPACE = 0x0100;
    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_BOOLEAN = 0x12;

    private final List<String> strings = new ArrayList<>();
    private final Element root = new Element("root");
    private final List<Element> stack = new ArrayList<>();

    public static final class Attribute {
        public final String name;
        public final String value;
        public final int type;
        public final int data;

        Attribute(String name, String value, int type, int data) {
            this.name = name;
            this.value = value;
            this.type = type;
            this.data = data;
        }
    }

    public static final class Element {
        public final String name;
        public final List<Attribute> attributes = new ArrayList<>();
        public final List<Element> children = new ArrayList<>();

        Element(String name) {
            this.name = name;
        }

        public String attribute(String key) {
            for (Attribute attribute : attributes) {
                if (key.equals(attribute.name)) return attribute.value;
            }
            return null;
        }

        public List<Element> childrenNamed(String childName) {
            List<Element> output = new ArrayList<>();
            for (Element child : children) {
                if (child.name.equals(childName)) output.add(child);
            }
            return output;
        }
    }

    public String packageName() {
        for (Element element : root.children) {
            if (!"manifest".equals(element.name)) continue;
            String value = element.attribute("package");
            if (value != null && value.length() > 0) return value;
        }
        return null;
    }

    /**
     * An attribute of the manifest element itself.
     *
     * The split requirements of a package live here: "isSplitRequired" and
     * "requiredSplitTypes" tell the package manager that the base cannot be
     * installed alone.
     */
    public String manifestAttribute(String key) {
        for (Element element : root.children) {
            if (!"manifest".equals(element.name)) continue;
            String value = element.attribute(key);
            if (value != null) return value;
        }
        return null;
    }

    /** Number of uses-split elements of the manifest. */
    public int usesSplitCount() {
        int count = 0;
        for (Element element : root.children) {
            if (!"manifest".equals(element.name)) continue;
            count += element.childrenNamed("uses-split").size();
        }
        return count;
    }

    /**
     * The minimum SDK version of the package, 0 when the manifest does not say.
     *
     * The value decides how the patched package is signed: the old (JAR)
     * signature hashes every entry of the package and is only needed by the
     * devices that do not know the v2 signature.
     */
    public int minSdkVersion() {
        for (Element element : root.children) {
            if (!"manifest".equals(element.name)) continue;
            for (Element child : element.childrenNamed("uses-sdk")) {
                String value = child.attribute("minSdkVersion");
                if (value == null || value.length() == 0) continue;
                try {
                    return Integer.parseInt(value.trim());
                } catch (Throwable ignored) {
                }
            }
        }
        return 0;
    }

    /**
     * Fully qualified launcher activity, or null when the APK has no launcher.
     *
     * <p>An activity that is declared as an "activity-alias" is the launcher
     * of a lot of apps: the alias has no class of its own, the real activity
     * is its "targetActivity". The old reader only looked at the "name" of
     * the alias, found nothing and the patch died with "could not hook the
     * launcher activity".</p>
     */
    public String launcherActivity() {
        String packageName = packageName();
        for (Element element : collect(root, "activity")) {
            if (!isLauncher(element)) continue;
            String name = element.attribute("name");
            if ("activity-alias".equals(element.name)) {
                name = element.attribute("targetActivity");
            }
            if (name == null || name.length() == 0) continue;
            String qualified = qualify(packageName, name);
            if (qualified != null) return qualified;
        }
        return null;
    }

    /**
     * The Application class of the package, or null when it uses the default
     * one.
     *
     * <p>The Application is the fallback of the hook: it runs before every
     * activity, so a launcher that has no lifecycle method of its own still
     * gets the payload.</p>
     */
    public String applicationClass() {
        String packageName = packageName();
        for (Element element : collect(root, "application")) {
            String name = element.attribute("name");
            if (name == null || name.length() == 0) continue;
            String qualified = qualify(packageName, name);
            if (qualified != null) return qualified;
        }
        return null;
    }

    /** Reads one attribute of the application element, such as appComponentFactory. */
    public String applicationAttribute(String key) {
        for (Element element : collect(root, "application")) {
            String value = element.attribute(key);
            if (value != null && value.length() > 0) return value;
        }
        return null;
    }

    /**
     * Expands a class name of the manifest.
     *
     * <p>A name that starts with a dot belongs to the package of the manifest
     * (".MainActivity"), a name without a dot belongs to it as well
     * ("MainActivity").</p>
     */
    public static String qualify(String packageName, String name) {
        if (name == null) return null;
        String body = name.trim();
        if (body.length() == 0) return null;
        if (body.startsWith(".")) {
            return packageName == null ? body.substring(1) : packageName + body;
        }
        if (body.indexOf('.') < 0 && packageName != null) return packageName + "." + body;
        return body;
    }

    /**
     * The split name of the APK.
     *
     * A base APK has no split name, every split carries one ("config.arm64_v8a"
     * for example). It is what tells a base from a split.
     */
    public String splitName() {
        for (Element element : root.children) {
            if (!"manifest".equals(element.name)) continue;
            String value = element.attribute("split");
            if (value != null && value.length() > 0) return value;
        }
        return null;
    }

    /** Walks the whole tree and collects every element with the given name. */
    private List<Element> collect(Element parent, String name) {
        List<Element> output = new ArrayList<>();
        for (Element child : parent.children) {
            if (name.equals(child.name) || "activity-alias".equals(child.name) && name.equals("activity")) {
                output.add(child);
            }
            output.addAll(collect(child, name));
        }
        return output;
    }

    private boolean isLauncher(Element activity) {
        for (Element filter : activity.childrenNamed("intent-filter")) {
            boolean main = false;
            boolean launcher = false;
            for (Element action : filter.childrenNamed("action")) {
                if ("android.intent.action.MAIN".equals(action.attribute("name"))) main = true;
            }
            for (Element category : filter.childrenNamed("category")) {
                if ("android.intent.category.LAUNCHER".equals(category.attribute("name"))) launcher = true;
            }
            if (main && launcher) return true;
        }
        return false;
    }

    /** Reads AndroidManifest.xml straight out of an APK. */
    public static AxmlReader read(File apk) throws IOException {
        ZipFile zip = new ZipFile(apk);
        try {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry == null) throw new IOException("APK has no AndroidManifest.xml");
            InputStream input = zip.getInputStream(entry);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) buffer.write(chunk, 0, read);
            AxmlReader reader = new AxmlReader();
            reader.parse(buffer.toByteArray());
            return reader;
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void parse(byte[] data) throws IOException {
        if (data.length < 8) throw new IOException("manifest too small");
        int type = readU16(data, 0);
        if (type != CHUNK_XML) throw new IOException("not a binary manifest");
        int offset = readU16(data, 2);
        while (offset + 8 <= data.length) {
            int chunkType = readU16(data, offset);
            int headerSize = readU16(data, offset + 2);
            int chunkSize = readI32(data, offset + 4);
            if (chunkSize <= 0 || offset + chunkSize > data.length) break;
            if (chunkType == CHUNK_STRING_POOL) {
                readStringPool(data, offset);
            } else if (chunkType == CHUNK_START_ELEMENT) {
                readStartElement(data, offset);
            } else if (chunkType == CHUNK_END_ELEMENT) {
                readEndElement(data, offset);
            } else if (chunkType == CHUNK_START_NAMESPACE) {
                // namespace declarations are not needed for the fields we read
            }
            offset += chunkSize;
        }
    }

    private void readStringPool(byte[] data, int offset) {
        int stringCount = readI32(data, offset + 8);
        int flags = readI32(data, offset + 16);
        int stringsStart = readI32(data, offset + 20);
        boolean utf8 = (flags & 0x100) != 0;
        int base = offset + 28;
        for (int index = 0; index < stringCount; index++) {
            int stringOffset = readI32(data, base + index * 4);
            int position = offset + stringsStart + stringOffset;
            if (position < 0 || position >= data.length) {
                strings.add("");
                continue;
            }
            strings.add(utf8 ? readUtf8(data, position) : readUtf16(data, position));
        }
    }

    private String readUtf16(byte[] data, int position) {
        int length = readU16(data, position);
        int cursor = position + 2;
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < length && cursor + 1 < data.length; index++) {
            builder.append((char) readU16(data, cursor));
            cursor += 2;
        }
        return builder.toString();
    }

    private String readUtf8(byte[] data, int position) {
        // The string data of a UTF-8 pool starts with the length of the string
        // in UTF-16 code units (one or two bytes) and then with the length in
        // bytes (one or two bytes). The old reader advanced three bytes for a
        // two byte UTF-16 length, so every string of 128 code units or more
        // was decoded from the wrong offset.
        int cursor = position;
        int utf16Length = data[cursor++] & 0xff;
        if ((utf16Length & 0x80) != 0) {
            utf16Length = ((utf16Length & 0x7f) << 8) | (data[cursor++] & 0xff);
        }
        int utf8Length = data[cursor++] & 0xff;
        if ((utf8Length & 0x80) != 0) {
            utf8Length = ((utf8Length & 0x7f) << 8) | (data[cursor++] & 0xff);
        }
        if (cursor + utf8Length > data.length) utf8Length = Math.max(0, data.length - cursor);
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < utf8Length && cursor < data.length; index++) {
            builder.append((char) (data[cursor] & 0xff));
            cursor += 1;
        }
        return builder.toString();
    }

    private void readStartElement(byte[] data, int offset) {
        int nameIndex = readI32(data, offset + 20);
        int attributeStart = readU16(data, offset + 24);
        int attributeSize = readU16(data, offset + 26);
        int attributeCount = readU16(data, offset + 28);
        Element element = new Element(string(nameIndex));
        // attributeStart is measured from the start of the element structure, which
        // begins after the 16 byte node header (line number + comment).
        int base = offset + 16 + attributeStart;
        for (int index = 0; index < attributeCount; index++) {
            int cursor = base + index * attributeSize;
            if (cursor + 20 > data.length) break;
            int attributeName = readI32(data, cursor + 4);
            int rawValue = readI32(data, cursor + 8);
            int valueType = data[cursor + 15] & 0xff;
            int valueData = readI32(data, cursor + 16);
            String value;
            if (valueType == TYPE_STRING) {
                value = string(valueData);
            } else if (rawValue >= 0) {
                value = string(rawValue);
            } else if (valueType == TYPE_INT_BOOLEAN) {
                // A boolean attribute carries its value in the typed value:
                // 0xffffffff is true, 0 is false.
                value = valueData != 0 ? "true" : "false";
            } else if (valueType == TYPE_INT_DEC) {
                // A decimal attribute (the version code for example).
                value = String.valueOf(valueData);
            } else {
                value = "0x" + Integer.toHexString(valueData);
            }
            element.attributes.add(new Attribute(string(attributeName), value, valueType, valueData));
        }
        if (stack.isEmpty()) {
            root.children.add(element);
        } else {
            stack.get(stack.size() - 1).children.add(element);
        }
        stack.add(element);
    }

    private void readEndElement(byte[] data, int offset) {
        int nameIndex = readI32(data, offset + 20);
        String name = string(nameIndex);
        for (int index = stack.size() - 1; index >= 0; index--) {
            if (stack.get(index).name.equals(name)) {
                stack.remove(index);
                return;
            }
        }
    }

    private String string(int index) {
        if (index < 0 || index >= strings.size()) return "";
        return strings.get(index);
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
    }

    private static int readI32(byte[] data, int offset) {
        return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16) | ((data[offset + 3] & 0xff) << 24);
    }
}
