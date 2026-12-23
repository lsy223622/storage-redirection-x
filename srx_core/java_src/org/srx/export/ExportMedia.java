package org.srx.export;

import android.system.Os;
import java.io.FileDescriptor;
import java.nio.charset.StandardCharsets;

final class ExportMedia {
    // 特权进程只读固定长度的文件头，解码和轨道解析留在普通应用身份下。
    static boolean matches(FileDescriptor fd, String mime) throws Exception {
        if (mime.isEmpty()) return true;
        byte[] data = new byte[16];
        if (Os.pread(fd, data, 0, data.length, 0) != data.length) return false;
        String header = new String(data, StandardCharsets.ISO_8859_1);
        switch (mime) {
            case "image/jpeg":
                return header.startsWith("\377\330\377");
            case "image/png":
                return header.startsWith("\211PNG\r\n\032\n") && header.startsWith("IHDR", 12);
            case "image/gif":
                return header.startsWith("GIF87a") || header.startsWith("GIF89a");
            case "image/webp":
                return header.startsWith("RIFF") && header.startsWith("WEBP", 8);
            case "video/mp4":
            case "audio/mp4":
                return header.startsWith("ftyp", 4);
            case "video/webm":
                return header.startsWith("\032\105\337\243");
            case "audio/mpeg":
                return header.startsWith("ID3") || (data[0] == -1 && (data[1] & 0xe6) == 0xe2);
            case "audio/flac":
                return header.startsWith("fLaC");
            case "audio/x-wav":
                return header.startsWith("RIFF") && header.startsWith("WAVE", 8);
            default:
                return false;
        }
    }
}
