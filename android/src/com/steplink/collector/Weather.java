package com.steplink.collector;

import android.content.Context;
import android.location.Address;
import android.location.Criteria;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;
import java.util.Locale;

/**
 * 手机天气：定位所在地 + 用户加的城市，一次给电脑端。
 * 数据源用 open-meteo（不需要密钥），城市名走 open-meteo 的搜索接口。
 */
public final class Weather {

    private Weather() {}

    /* ---------------- 城市列表（存 Prefs） ---------------- */

    public static JSONArray savedCities(Context c) {
        JSONArray out = new JSONArray();
        try {
            String s = Prefs.get(c, "weatherCities", "");
            if (s != null && s.length() > 0) out = new JSONArray(s);
        } catch (Exception ignored) {}
        return out;
    }

    private static void saveCities(Context c, JSONArray arr) {
        Prefs.set(c, "weatherCities", arr.toString());
    }

    /** 加一个城市；name+lat+lon */
    public static JSONObject addCity(Context c, String name, double lat, double lon) {
        JSONObject r = new JSONObject();
        try {
            JSONArray arr = savedCities(c);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && name.equals(o.optString("name"))) {
                    r.put("ok", true);
                    r.put("dup", true);
                    return r;
                }
            }
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("lat", lat);
            o.put("lon", lon);
            arr.put(o);
            saveCities(c, arr);
            r.put("ok", true);
            r.put("name", name);
        } catch (Exception e) {
            try { r.put("ok", false); r.put("error", "加城市失败"); } catch (Exception ignored) {}
        }
        return r;
    }

    public static JSONObject removeCity(Context c, String name) {
        JSONObject r = new JSONObject();
        try {
            JSONArray arr = savedCities(c);
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (name != null && name.equals(o.optString("name"))) continue;
                next.put(o);
            }
            saveCities(c, next);
            r.put("ok", true);
        } catch (Exception e) {
            try { r.put("ok", false); r.put("error", "删城市失败"); } catch (Exception ignored) {}
        }
        return r;
    }

    /* ---------------- 定位 ---------------- */

    /** 当前所在地（拿不到就返回 null） */
    public static JSONObject here(Context c) {
        // 反查城市名要走 Geocoder（网络），慢且没必要每次都做，缓存 10 分钟
        JSONObject cached = cacheGet("here");
        if (cached != null) return cached;
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = null;
                try { l = lm.getLastKnownLocation(p); } catch (Exception ignored) {}
                if (l == null) continue;
                if (best == null || l.getTime() > best.getTime()) best = l;
            }
            if (best == null) {
                Criteria cr = new Criteria();
                cr.setAccuracy(Criteria.ACCURACY_COARSE);
                String p = lm.getBestProvider(cr, true);
                if (p != null) best = lm.getLastKnownLocation(p);
            }
            if (best == null) return null;
            String name = "当前位置";
            try {
                Geocoder gc = new Geocoder(c, Locale.CHINA);
                List<Address> list = gc.getFromLocation(best.getLatitude(), best.getLongitude(), 1);
                if (list != null && !list.isEmpty()) {
                    Address a = list.get(0);
                    String city = a.getLocality();
                    if (city == null || city.length() == 0) city = a.getSubAdminArea();
                    if (city == null || city.length() == 0) city = a.getAdminArea();
                    if (city != null && city.length() > 0) name = city;
                }
            } catch (Exception ignored) {}
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("lat", best.getLatitude());
            o.put("lon", best.getLongitude());
            o.put("here", true);
            cachePut("here", o);
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------------- 天气 ---------------- */

    /** 城市天气缓存：key=name|lat|lon，value=[时间戳, 结果]。天气十几分钟一变，10 分钟内不重复请求 */
    private static final java.util.concurrent.ConcurrentHashMap<String, Object[]> CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, Object[]>();
    private static final long CACHE_TTL = 10 * 60 * 1000L;

    private static String cacheKey(String name, double lat, double lon) {
        return name + "|" + lat + "|" + lon;
    }

    private static JSONObject cacheGet(String key) {
        Object[] v = CACHE.get(key);
        if (v == null) return null;
        long ts = (Long) v[0];
        if (System.currentTimeMillis() - ts > CACHE_TTL) {
            CACHE.remove(key);
            return null;
        }
        return (JSONObject) v[1];
    }

    private static void cachePut(String key, JSONObject val) {
        if (val == null) return;
        if (CACHE.size() > 80) CACHE.clear();
        CACHE.put(key, new Object[]{System.currentTimeMillis(), val});
    }

    /** 所有要显示的城市：第一个是当前位置，后面是用户加的，顺序从左到右 */
    public static JSONObject all(Context c) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        JSONObject me = null;
        final java.util.concurrent.ExecutorService[] poolHolder =
                new java.util.concurrent.ExecutorService[1];
        try {
            // 先说清楚慢在哪：以前是「当前位置 → 城市1 → 城市2 …」一个个串行抓，
            // 每个城市还要抓两次（天气 + 空气质量），任何一次超时都要等满 8 秒。
            // 现在改成并发 + 缓存，重复点天气菜单基本是秒开。
            poolHolder[0] = java.util.concurrent.Executors.newFixedThreadPool(4);
            java.util.concurrent.ExecutorService pool = poolHolder[0];
            try {
                java.util.concurrent.Future<JSONObject> hereF =
                        pool.submit(new java.util.concurrent.Callable<JSONObject>() {
                            public JSONObject call() {
                                try {
                                    return here(c);
                                } catch (Throwable e) {
                                    return null;
                                }
                            }
                        });
                try {
                    me = hereF.get(6, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                }

                final java.util.List<String[]> targets = new java.util.ArrayList<String[]>();
                if (me != null) {
                    targets.add(new String[]{me.optString("name"), String.valueOf(me.optDouble("lat")),
                            String.valueOf(me.optDouble("lon")), "1"});
                }
                JSONArray saved = savedCities(c);
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject o = saved.optJSONObject(i);
                    if (o == null) continue;
                    targets.add(new String[]{o.optString("name"), String.valueOf(o.optDouble("lat")),
                            String.valueOf(o.optDouble("lon")), "0"});
                }

                java.util.List<java.util.concurrent.Future<JSONObject>> fs =
                        new java.util.ArrayList<java.util.concurrent.Future<JSONObject>>();
                for (final String[] t : targets) {
                    fs.add(pool.submit(new java.util.concurrent.Callable<JSONObject>() {
                        public JSONObject call() {
                            try {
                                JSONObject one = forCity(t[0], Double.parseDouble(t[1]),
                                        Double.parseDouble(t[2]));
                                if (one != null && "1".equals(t[3])) one.put("here", true);
                                return one;
                            } catch (Throwable e) {
                                return null;
                            }
                        }
                    }));
                }
                for (int i = 0; i < fs.size(); i++) {
                    try {
                        JSONObject one = fs.get(i).get(10, java.util.concurrent.TimeUnit.SECONDS);
                        if (one != null) items.put(one);
                    } catch (Throwable ignored) {
                    }
                }
            } finally {
                pool.shutdownNow();
            }
            out.put("ok", true);
            out.put("items", items);
            out.put("location", me != null);
            if (items.length() == 0) out.put("error", "拿不到天气：先在设置里给定位权限，或者加一个城市");
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("items", items);
                out.put("error", "读天气失败：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 一个城市的当前天气 + 逐小时 + 未来 15 天 + 空气质量 */
    public static JSONObject forCity(String name, double lat, double lon) {
        String ck = cacheKey(name, lat, lon);
        JSONObject hit = cacheGet(ck);
        if (hit != null) return hit;
        try {
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat +
                    "&longitude=" + lon +
                    "&current=temperature_2m,weather_code,relative_humidity_2m,wind_speed_10m,apparent_temperature,wind_direction_10m" +
                    "&hourly=temperature_2m,weather_code,precipitation,precipitation_probability" +
                    "&daily=temperature_2m_max,temperature_2m_min,weather_code,precipitation_sum," +
                    "precipitation_probability_max,wind_speed_10m_max,wind_direction_10m_dominant,sunrise,sunset" +
                    "&timezone=Asia%2FShanghai&forecast_days=15&forecast_hours=12";
            JSONObject j = getJson(url);
            if (j == null) return null;
            JSONObject cur = j.optJSONObject("current");
            JSONObject daily = j.optJSONObject("daily");
            JSONObject hourly = j.optJSONObject("hourly");
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("lat", lat);
            o.put("lon", lon);

            if (cur != null) {
                int code = cur.optInt("weather_code", -1);
                o.put("temp", Math.round(cur.optDouble("temperature_2m", 0)));
                o.put("feels", Math.round(cur.optDouble("apparent_temperature", 0)));
                o.put("humidity", cur.optInt("relative_humidity_2m", 0));
                o.put("wind", Math.round(cur.optDouble("wind_speed_10m", 0)));
                o.put("code", code);
                o.put("text", text(code));
                o.put("icon", icon(code));
                o.put("updated", cur.optString("time", ""));
            }

            // 逐小时：从现在开始的 8 个整点
            if (hourly != null) {
                JSONArray times = hourly.optJSONArray("time");
                JSONArray temps = hourly.optJSONArray("temperature_2m");
                JSONArray codes = hourly.optJSONArray("weather_code");
                JSONArray precs = hourly.optJSONArray("precipitation");
                JSONArray probs = hourly.optJSONArray("precipitation_probability");
                JSONArray hours = new JSONArray();
                int n = times == null ? 0 : times.length();
                int start = 0;
                String nowH = cur == null ? "" : cur.optString("time", "");
                for (int i = 0; i < n; i++) {
                    String t = times.optString(i, "");
                    if (nowH.length() >= 13 && t.compareTo(nowH.substring(0, 13)) >= 0) {
                        start = i;
                        break;
                    }
                }
                for (int i = start; i < n && hours.length() < 8; i++) {
                    JSONObject h = new JSONObject();
                    String t = times.optString(i, "");
                    h.put("time", t);
                    h.put("hour", t.length() >= 13 ? t.substring(11, 13) + ":00" : t);
                    h.put("temp", Math.round(temps == null ? 0 : temps.optDouble(i, 0)));
                    int cd = codes == null ? -1 : codes.optInt(i, -1);
                    h.put("code", cd);
                    h.put("icon", icon(cd));
                    h.put("text", text(cd));
                    double pr = precs == null ? 0 : precs.optDouble(i, 0);
                    h.put("precip", Math.round(pr * 10) / 10.0);
                    h.put("prob", probs == null ? 0 : probs.optInt(i, 0));
                    h.put("rain", pr > 0.1 ? ("雨 " + (Math.round(pr * 10) / 10.0) + "mm") : "无雨");
                    hours.put(h);
                }
                o.put("hours", hours);
            }

            if (daily != null) {
                JSONArray dates = daily.optJSONArray("time");
                JSONArray maxs = daily.optJSONArray("temperature_2m_max");
                JSONArray mins = daily.optJSONArray("temperature_2m_min");
                JSONArray codes = daily.optJSONArray("weather_code");
                JSONArray rains = daily.optJSONArray("precipitation_sum");
                JSONArray probs = daily.optJSONArray("precipitation_probability_max");
                JSONArray winds = daily.optJSONArray("wind_speed_10m_max");
                JSONArray windDirs = daily.optJSONArray("wind_direction_10m_dominant");
                JSONArray days = new JSONArray();
                int n = dates == null ? 0 : dates.length();
                for (int i = 0; i < n; i++) {
                    JSONObject d = new JSONObject();
                    String ds = dates.optString(i, "");
                    d.put("date", ds);
                    d.put("max", Math.round(maxs == null ? 0 : maxs.optDouble(i, 0)));
                    d.put("min", Math.round(mins == null ? 0 : mins.optDouble(i, 0)));
                    int cd = codes == null ? -1 : codes.optInt(i, -1);
                    d.put("code", cd);
                    d.put("text", text(cd));
                    d.put("icon", icon(cd));
                    d.put("nightIcon", nightIcon(cd));
                    d.put("rain", Math.round((rains == null ? 0 : rains.optDouble(i, 0)) * 10) / 10.0);
                    d.put("prob", probs == null ? 0 : probs.optInt(i, 0));
                    d.put("windMax", Math.round(winds == null ? 0 : winds.optDouble(i, 0)));
                    d.put("windDir", windDir(windDirs == null ? -1 : windDirs.optDouble(i, -1)));
                    days.put(d);
                }
                o.put("daily", days);
                if (days.length() > 0) o.put("summary", summary(days.optJSONObject(0)));
            }

            // 空气质量
            JSONObject aq = airQuality(lat, lon);
            if (aq != null) {
                o.put("aqi", aq.optInt("aqi", -1));
                o.put("aqiText", aqiText(aq.optInt("aqi", -1)));
                o.put("pm25", aq.optInt("pm25", -1));
            }
            cachePut(ck, o);
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** 空气质量（open-meteo 的空气质量接口） */
    private static JSONObject airQuality(double lat, double lon) {
        try {
            String url = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + lat +
                    "&longitude=" + lon + "&current=us_aqi,pm2_5&timezone=Asia%2FShanghai";
            JSONObject j = getJson(url);
            if (j == null) return null;
            JSONObject cur = j.optJSONObject("current");
            if (cur == null) return null;
            JSONObject o = new JSONObject();
            o.put("aqi", Math.round(cur.optDouble("us_aqi", -1)));
            o.put("pm25", Math.round(cur.optDouble("pm2_5", -1)));
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    static String aqiText(int aqi) {
        if (aqi < 0) return "";
        if (aqi <= 50) return "优";
        if (aqi <= 100) return "良";
        if (aqi <= 150) return "轻度污染";
        if (aqi <= 200) return "中度污染";
        if (aqi <= 300) return "重度污染";
        return "严重污染";
    }

    /** 风力等级（蒲福风级，按 km/h 折算） */
    static int windLevel(double kmh) {
        double[] bounds = {1, 5, 11, 19, 28, 38, 49, 61, 74, 88, 102, 117};
        for (int i = 0; i < bounds.length; i++) {
            if (kmh <= bounds[i]) return i;
        }
        return 12;
    }

    /** 风向度数转文字 */
    static String windDir(double deg) {
        if (deg < 0) return "";
        String[] names = {"北", "东北", "东", "东南", "南", "西南", "西", "西北"};
        int idx = (int) Math.round(((deg % 360) / 45.0)) % 8;
        return names[idx] + "风";
    }

    /** 天气概况：今天白天到夜间，多云转晴，东风 2 级。 */
    static String summary(JSONObject today) {
        try {
            String day = today.optString("text", "");
            String dir = today.optString("windDir", "");
            int lv = windLevel(today.optDouble("windMax", 0));
            StringBuilder sb = new StringBuilder();
            sb.append("今天白天到夜间，");
            if (day.length() > 0) sb.append(day).append("，");
            if (dir.length() > 0) sb.append(dir);
            sb.append(lv).append(" 级。");
            double rain = today.optDouble("rain", 0);
            if (rain > 0) sb.append("预计降水 ").append(rain).append(" 毫米。");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 按名字搜城市（给电脑端加城市用） */
    public static JSONObject search(String q) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        try {
            if (q == null || q.trim().length() == 0) {
                out.put("ok", true);
                out.put("items", items);
                return out;
            }
            String url = "https://geocoding-api.open-meteo.com/v1/search?name=" +
                    URLEncoder.encode(q.trim(), "UTF-8") + "&count=8&language=zh&format=json";
            JSONObject j = getJson(url);
            JSONArray res = j == null ? null : j.optJSONArray("results");
            if (res != null) {
                for (int i = 0; i < res.length(); i++) {
                    JSONObject r = res.optJSONObject(i);
                    if (r == null) continue;
                    String country = r.optString("country", "");
                    if (country.length() > 0 && !country.contains("中国")) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", r.optString("name"));
                    o.put("lat", r.optDouble("latitude"));
                    o.put("lon", r.optDouble("longitude"));
                    o.put("admin", r.optString("admin1", ""));
                    items.put(o);
                }
            }
            out.put("ok", true);
            out.put("items", items);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("items", items);
                out.put("error", "搜索失败：" + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    /* ---------------- 网络 ---------------- */

    private static JSONObject getJson(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return new JSONObject(sb.toString());
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /* ---------------- 代码转文字 ---------------- */

    static String text(int code) {
        if (code < 0) return "";
        if (code == 0) return "晴";
        if (code == 1) return "大部晴朗";
        if (code == 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 57) return "毛毛雨";
        if (code >= 61 && code <= 67) return "雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code == 85 || code == 86) return "阵雪";
        if (code >= 95) return "雷阵雨";
        return "多云";
    }

    static String nightIcon(int code) {
        if (code == 0) return "🌙";
        if (code == 1 || code == 2) return "☁";
        return icon(code);
    }

    static String icon(int code) {
        if (code < 0) return "·";
        if (code == 0) return "☀";
        if (code <= 2) return "⛅";
        if (code == 3) return "☁";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 67) return "☂";
        if (code >= 71 && code <= 86) return "❄";
        if (code >= 95) return "⚡";
        return "☁";
    }
}
