package com.steplink.collector;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * 探针：看看指定应用（比如 Amoo）有没有对外开放的数据入口。
 * 有线就接数据，没线就只能另找办法——不靠读屏幕。
 */
public final class DataProbe {

    private DataProbe() {
    }

    /** 列出包含关键字的应用及其对外 provider / service */
    public static JSONObject scan(Context ctx, String keyword) {
        JSONObject out = new JSONObject();
        JSONArray apps = new JSONArray();
        try {
            List<PackageInfo> list = ctx.getPackageManager().getInstalledPackages(
                    android.content.pm.PackageManager.GET_PROVIDERS
                            | android.content.pm.PackageManager.GET_SERVICES);
            String kw = keyword == null ? "" : keyword.toLowerCase();
            for (PackageInfo pi : list) {
                String pkg = pi.packageName == null ? "" : pi.packageName;
                if (kw.length() > 0 && !pkg.toLowerCase().contains(kw)) continue;
                boolean hasExported = false;
                JSONArray providers = new JSONArray();
                if (pi.providers != null) {
                    for (ProviderInfo pr : pi.providers) {
                        JSONObject o = new JSONObject();
                        o.put("authority", pr.authority == null ? "" : pr.authority);
                        o.put("exported", pr.exported);
                        o.put("readPermission", pr.readPermission == null ? "" : pr.readPermission);
                        providers.put(o);
                        if (pr.exported && pr.authority != null && pr.authority.length() > 0) hasExported = true;
                    }
                }
                JSONArray services = new JSONArray();
                if (pi.services != null) {
                    for (ServiceInfo sv : pi.services) {
                        if (!sv.exported) continue;
                        services.put(sv.name);
                        hasExported = true;
                    }
                }
                if (!hasExported && providers.length() == 0) continue;
                JSONObject app = new JSONObject();
                app.put("pkg", pkg);
                app.put("providers", providers);
                app.put("services", services);
                apps.put(app);
            }
            out.put("ok", true);
            out.put("apps", apps);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** 查一个权限的保护级别：0=normal 1=dangerous 2=signature 3=signatureOrSystem */
    public static JSONObject perm(Context ctx, String name) {
        JSONObject out = new JSONObject();
        try {
            android.content.pm.PermissionInfo pi = ctx.getPackageManager().getPermissionInfo(name, 0);
            out.put("ok", true);
            out.put("name", pi.name);
            out.put("protectionLevel", pi.protectionLevel);
            out.put("protection", pi.protectionLevel & 0xf);
            out.put("packageName", pi.packageName == null ? "" : pi.packageName);
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return out;
    }

    /** 试着查一个 content:// 地址的表清单与样本 */
    public static JSONObject query(Context ctx, String uri) {
        JSONObject out = new JSONObject();
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse(uri), null, null, null, null);
            if (c == null) {
                out.put("ok", false);
                out.put("error", "拿不到游标");
                return out;
            }
            String[] cols = c.getColumnNames();
            JSONArray names = new JSONArray();
            for (String s : cols) names.put(s);
            out.put("ok", true);
            out.put("columns", names);
            JSONArray rows = new JSONArray();
            int n = 0;
            while (c.moveToNext() && n < 20) {
                JSONObject row = new JSONObject();
                for (int i = 0; i < cols.length && i < 24; i++) {
                    String v;
                    try {
                        v = c.getString(i);
                    } catch (Exception e) {
                        v = "";
                    }
                    row.put(cols[i], v == null ? "" : (v.length() > 120 ? v.substring(0, 120) : v));
                }
                rows.put(row);
                n++;
            }
            out.put("rows", rows);
            out.put("count", c.getCount());
        } catch (Throwable e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        } finally {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
        return out;
    }
}
