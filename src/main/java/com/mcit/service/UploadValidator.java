package com.mcit.service;

import org.apache.pdfbox.cos.*;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.tika.Tika;

import javax.imageio.ImageIO;
import javax.imageio.stream.FileImageInputStream;
import java.io.*;
import java.nio.file.*;
import java.util.*;

final class UploadValidator {
    private static final Tika TIKA = new Tika();
    private static final Set<String> BLOCKED_KEYS = Set.of("JS", "JavaScript", "EmbeddedFiles", "EF", "XFA");
    private static final Set<String> BLOCKED = Set.of("JS", "JavaScript", "Launch", "EmbeddedFiles",
            "EmbeddedFile", "EF", "RichMedia", "XFA", "ImportData", "SubmitForm");

    static void check(Path path, String mime) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            require(mime.equals(TIKA.detect(in)));
        }
        if (mime.equals("application/pdf")) {
            try (var input = new RandomAccessReadBufferedFile(path.toFile());
                 var pdf = new PDFParser(input).parse(false)) {
                require(!pdf.isEncrypted() && pdf.getNumberOfPages() > 0);
                inspect(pdf.getDocument().getTrailer());
                int pages = 0;
                for (var page : pdf.getPages()) {
                    require(++pages <= 25000 && page.getMediaBox() != null);
                }
                require(pages == pdf.getNumberOfPages());
            }
        } else {
            try (var input = new FileImageInputStream(path.toFile())) {
                var readers = ImageIO.getImageReaders(input);
                require(readers.hasNext());
                var reader = readers.next();
                try {
                    reader.setInput(input, true, true);
                    reader.addIIOReadWarningListener((source, warning) -> {
                        throw new IllegalArgumentException();
                    });
                    int w = reader.getWidth(0), h = reader.getHeight(0);
                    require(w > 0 && h > 0 && w <= 10000 && h <= 10000 && (long) w * h <= 16000000);
                    reader.read(0).flush();
                } finally {
                    reader.dispose();
                }
            }
        }
    }

    // Traverse indirect objects too, without extracting text, rendering or expanding page streams.
    private static void inspect(COSBase root) throws IOException {
        var seen = Collections.newSetFromMap(new IdentityHashMap<COSBase, Boolean>());
        var queue = new ArrayDeque<COSBase>();
        queue.add(root);
        int remaining = 1000000;
        long start = System.nanoTime();
        while (!queue.isEmpty()) {
            require(System.nanoTime() - start < 15_000_000_000L);
            COSBase item = queue.remove();
            if (!seen.add(item)) continue;
            if (item instanceof COSObject ref) {
                require(--remaining >= 0);
                COSBase value = ref.getObject();
                if (value != null) queue.add(value);
            } else if (item instanceof COSDictionary dict) {
                for (var entry : dict.entrySet()) {
                    require(--remaining >= 0);
                    String key = entry.getKey().getName();
                    require(!BLOCKED_KEYS.contains(key));
                    if (key.equals("S") || key.equals("Type") || key.equals("Subtype")) {
                        require(!BLOCKED.contains(dict.getNameAsString(entry.getKey(), "")));
                    }
                    queue.add(entry.getValue());
                }
            } else if (item instanceof COSArray array) {
                for (var child : array) {
                    require(--remaining >= 0);
                    if (child != null) queue.add(child);
                }
            }
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid document");
    }
}
