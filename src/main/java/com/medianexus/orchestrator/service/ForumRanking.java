package com.medianexus.orchestrator.service;

import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;

final class ForumRanking {
    record Post(long tid, String day, String title, long views, long replies) {}
    record Row(Post post, int position, double heat, double rating, String badge, String reason) {}
    static final String MULTI = "多视频，等待手动选择";
    static final String REVIEW = "需人工核对帖子描述";
    static final String EXCLUDED = "奖励帖，不参与排行";
    private static final Pattern REWARD = Pattern.compile("回复.{0,3}(金|币|奖|积分)|回帖.{0,3}(金|币|奖|积分)|红包|发金币|有奖");
    private static final Pattern REVIEW_WORDS = Pattern.compile("偷拍|偷录|盗摄|私密|流出|泄露|泄密|强奸|强暴|迷奸|醉酒|学生|高中|初中|未成年|幼女|萝莉|校园|学妹|未满|1[0-7]岁|不知情|强迫|暴力|换脸|下药|针孔|偷窥|外流|裸贷");
    private static final Pattern SIZE = Pattern.compile("(?<![.0-9])([0-9]+(?:[.][0-9]+)?) *([GMT])(?:I?B)?(?![A-Z])");
    private static final Pattern VIDEOS = Pattern.compile("([0-9]+) *V(?![A-Z])");

    static String reason(String title, int min, int max) {
        String value = Normalizer.normalize(title, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        if (REWARD.matcher(value).find()) return EXCLUDED;
        if (REVIEW_WORDS.matcher(value).find()) return REVIEW;
        var videos = VIDEOS.matcher(value);
        if (!videos.find()) return "未标明视频数量";
        if (!videos.group(1).equals("1") || videos.find()) return MULTI;
        if (value.matches(".*[0-9]+ *P(?![A-Z]).*")) return "含图片或图片数量标记";
        var size = SIZE.matcher(value);
        if (!size.find()) return "未标明容量";
        double mb = Double.parseDouble(size.group(1)) * switch (size.group(2)) {
            case "G" -> 1000;
            case "T" -> 1000000;
            default -> 1;
        };
        if (size.find()) return "容量标记不唯一";
        return mb < min || mb > max ? "超出自动入库容量" : "";
    }

    static List<Row> rank(Collection<Post> posts, boolean history, int min, int max) {
        Map<Long,Post> unique = new LinkedHashMap<>();
        for (Post post : posts) {
            LocalDate.parse(post.day());
            if (post.tid() <= 0 || post.title().isBlank() || post.views()<0 || post.replies()<0)
                throw new IllegalArgumentException("帖子字段异常");
            unique.putIfAbsent(post.tid(), post);
        }
        var pool = unique.values().stream().filter(p -> !REWARD.matcher(p.title()).find()).toList();
        Map<Long,Double> heat = new HashMap<>();
        weigh(pool, Post::views, 60, heat);
        weigh(pool, Post::replies, 40, heat);
        var sorted = pool.stream().sorted(Comparator.<Post>comparingDouble(p -> heat.get(p.tid())).reversed()
                .thenComparing(Comparator.comparingLong(Post::views).reversed()).thenComparingLong(Post::tid)).toList();
        List<Row> rows = new ArrayList<>();
        for (Post p : sorted) {
            int index = rows.size();
            String badge = history ? (index * 100 < sorted.size() ? "热门精选" : "") : (index == 0 ? "当日最佳" : "");
            rows.add(new Row(p, index+1, Math.round(heat.get(p.tid())*100)/100.0,
                    rating(index/(double)Math.max(1, sorted.size()-1)), badge, reason(p.title(),min,max)));
        }
        for (Post p : unique.values()) if (!heat.containsKey(p.tid())) rows.add(new Row(p,0,0,0,"",EXCLUDED));
        return rows;
    }

    private static void weigh(List<Post> pool, ToLongFunction<Post> field, int weight, Map<Long,Double> scores) {
        var sorted = pool.stream().sorted(Comparator.comparingLong(field)).toList();
        for (int i=0, j; i<sorted.size(); i=j) {
            j=i+1;
            while (j<sorted.size() && field.applyAsLong(sorted.get(j))==field.applyAsLong(sorted.get(i))) j++;
            double value = weight * (i+j-1.0)/(2*Math.max(1,sorted.size()-1));
            for (int n=i;n<j;n++) scores.merge(sorted.get(n).tid(),value,Double::sum);
        }
    }

    private static double rating(double p) {
        double value = p<=.01 ? 10-20*p : p<=.05 ? 9.8-15*(p-.01)
                : p<=.10 ? 9.2-8*(p-.05) : 8.8-4*(p-.10);
        return Math.round(value*10)/10.0;
    }
}
