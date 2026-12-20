package com.medianexus.orchestrator.service;

import java.util.regex.Pattern;

final class ForumTitle {
    // A number or platform name in the work itself may be meaningful. Strip only complete leading tags.
    private static final Pattern TAG = Pattern.compile("^[【\\[(]([^】\\])]{1,80})[】\\])]");
    private static final Pattern SOURCE = Pattern.compile(
            "(?i)(?:自转|自抓|自购|自传|转载|搬运|自压|115(?:网盘)?|夸克(?:网盘)?|百度网盘|迅雷|电驴|ed2k|色花堂)+");

    private static String stripSourceTags(String value) {
        String rest = value.strip();
        while (true) {
            var tag = TAG.matcher(rest);
            if (!tag.find()) return rest;
            String label = tag.group(1).replaceAll("[\\s+.,，/、|·:_-]+", "")
                    .replaceFirst("链接$", "");
            if (!label.isEmpty() && !SOURCE.matcher(label).matches()) return rest;
            rest = rest.substring(tag.end()).replaceFirst("^[\\s+_.:·-]+", "");
        }
    }

    static String clean(String title){
        String value=stripSourceTags(java.text.Normalizer.normalize(title,java.text.Normalizer.Form.NFKC))
                .replaceAll("(?i)ed2k://\\S+|(?i)ed2k|电驴|色花堂|\\b20\\d{2}[-./]\\d{1,2}[-./]\\d{1,2}\\b"," ")
                .replaceAll("(?i)\\d+(?:\\.\\d+)?\\s*(?:[gmt](?:i?b)?|[vp])(?![a-z])"," ")
                .replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]+"," ").replaceAll("[【\\[(（][\\s,+._-]*[]】)）]"," ")
                .replaceAll("\\s+"," ").replaceAll("^[\\s+_.-]+|[\\s+_.-]+$","");
        if(value.isBlank())throw new IllegalArgumentException();
        return value.substring(0,value.offsetByCodePoints(0,Math.min(48,value.codePointCount(0,value.length())))).strip();
    }
}
