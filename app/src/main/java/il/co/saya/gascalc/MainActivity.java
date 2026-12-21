package il.co.saya.gascalc;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final int REQ_PHOTO = 11, REQ_VIDEO = 12, REQ_GALLERY = 13;
    private static final String AUTH = "il.co.saya.gascalc.files";
    private static final int MAX_SIDE = 2000;

    private WebView web;
    private String pendingRoom;
    private File pendingFile;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        if (savedInstanceState != null) {
            pendingRoom = savedInstanceState.getString("pendingRoom");
            String pf = savedInstanceState.getString("pendingFile");
            if (pf != null) pendingFile = new File(pf);
        }
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (pendingRoom != null) out.putString("pendingRoom", pendingRoom);
        if (pendingFile != null) out.putString("pendingFile", pendingFile.getAbsolutePath());
    }

    private File roomDir(String room) {
        String safe = room == null ? "x" : room.replaceAll("[^A-Za-z0-9_-]", "_");
        File d = new File(new File(getFilesDir(), "media"), safe);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void toast(String t) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, t, Toast.LENGTH_SHORT).show());
    }

    private void sendToPage(JSONArray items) {
        final String js = "window.onMedia&&window.onMedia(" + JSONObject.quote(pendingRoom == null ? "" : pendingRoom) + "," + items.toString() + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    /* ---------- images ---------- */
    private int exifRotation(File f) {
        try {
            int o = new ExifInterface(f.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Exception ignored) { }
        return 0;
    }

    /** Downscale (max side 2000px), fix rotation, save as JPEG over the same file. */
    private void shrinkImage(File f) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int side = Math.max(o.outWidth, o.outHeight);
            int rot = exifRotation(f);
            if (side <= 0) return;
            if (side <= MAX_SIDE && rot == 0) return;
            int sample = 1;
            while (side / (sample * 2) >= MAX_SIDE) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
            if (b == null) return;
            float scale = Math.min(1f, (float) MAX_SIDE / Math.max(b.getWidth(), b.getHeight()));
            Matrix m = new Matrix();
            m.postScale(scale, scale);
            if (rot != 0) m.postRotate(rot);
            Bitmap out = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            try (OutputStream os = new FileOutputStream(f)) {
                out.compress(Bitmap.CompressFormat.JPEG, 85, os);
            }
            if (out != b) out.recycle();
            b.recycle();
        } catch (Throwable ignored) { }
    }

    private String videoThumb(File v) {
        try {
            Bitmap t = ThumbnailUtils.createVideoThumbnail(v.getAbsolutePath(), MediaStore.Images.Thumbnails.MINI_KIND);
            if (t == null) return "";
            File th = new File(v.getParentFile(), v.getName() + ".jpg");
            try (OutputStream os = new FileOutputStream(th)) {
                t.compress(Bitmap.CompressFormat.JPEG, 80, os);
            }
            t.recycle();
            return th.getAbsolutePath();
        } catch (Throwable e) {
            return "";
        }
    }

    private JSONObject item(File f, String type) throws Exception {
        JSONObject o = new JSONObject();
        o.put("f", f.getAbsolutePath());
        o.put("t", type);
        o.put("th", "vid".equals(type) ? videoThumb(f) : "");
        o.put("ts", System.currentTimeMillis());
        o.put("note", "");
        return o;
    }

    private File copyIn(Uri u, String room) throws Exception {
        String mime = getContentResolver().getType(u);
        boolean vid = mime != null && mime.startsWith("video");
        String ext = vid ? (mime.contains("quicktime") ? ".mov" : ".mp4") : ".jpg";
        File f = new File(roomDir(room), UUID.randomUUID().toString().substring(0, 8) + ext);
        try (InputStream in = getContentResolver().openInputStream(u); OutputStream os = new FileOutputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        if (!vid) shrinkImage(f);
        return f;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PHOTO && req != REQ_VIDEO && req != REQ_GALLERY) return;
        final File target = pendingFile;
        final String room = pendingRoom;
        if (res != RESULT_OK) {
            if (target != null && target.exists() && target.length() == 0) target.delete();
            return;
        }
        toast("שומר...");
        new Thread(() -> {
            JSONArray arr = new JSONArray();
            try {
                if (req == REQ_PHOTO) {
                    if (target != null && target.exists() && target.length() > 0) {
                        shrinkImage(target);
                        arr.put(item(target, "img"));
                    }
                } else if (req == REQ_VIDEO) {
                    if (target != null && target.exists() && target.length() > 0) {
                        arr.put(item(target, "vid"));
                    } else if (data != null && data.getData() != null) {
                        File f = copyIn(data.getData(), room);
                        arr.put(item(f, "vid"));
                    }
                } else {
                    ArrayList<Uri> uris = new ArrayList<>();
                    if (data != null && data.getClipData() != null) {
                        ClipData cd = data.getClipData();
                        for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
                    } else if (data != null && data.getData() != null) {
                        uris.add(data.getData());
                    }
                    for (Uri u : uris) {
                        try {
                            String mime = getContentResolver().getType(u);
                            File f = copyIn(u, room);
                            arr.put(item(f, mime != null && mime.startsWith("video") ? "vid" : "img"));
                        } catch (Exception e) {
                            toast("קובץ אחד לא נשמר");
                        }
                    }
                }
            } catch (Exception e) {
                toast("השמירה נכשלה");
            }
            pendingRoom = room;
            sendToPage(arr);
        }).start();
    }

    private class Bridge {
        private SharedPreferences prefs() {
            return getSharedPreferences("gascalc", Context.MODE_PRIVATE);
        }

        @JavascriptInterface
        public String load() {
            return prefs().getString("db", null);
        }

        @JavascriptInterface
        public void save(String json) {
            prefs().edit().putString("db", json).apply();
        }

        @JavascriptInterface
        public boolean hasMedia() {
            return true;
        }

        /** kind: photo | video | gallery */
        @JavascriptInterface
        public void pickMedia(String room, String kind) {
            runOnUiThread(() -> {
                pendingRoom = room;
                pendingFile = null;
                try {
                    if ("gallery".equals(kind)) {
                        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                        i.setType("*/*");
                        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        startActivityForResult(Intent.createChooser(i, "בחירת תמונות וסרטונים"), REQ_GALLERY);
                        return;
                    }
                    boolean vid = "video".equals(kind);
                    pendingFile = new File(roomDir(room), UUID.randomUUID().toString().substring(0, 8) + (vid ? ".mp4" : ".jpg"));
                    Uri out = FileProvider.getUriForFile(MainActivity.this, AUTH, pendingFile);
                    Intent i = new Intent(vid ? MediaStore.ACTION_VIDEO_CAPTURE : MediaStore.ACTION_IMAGE_CAPTURE);
                    i.putExtra(MediaStore.EXTRA_OUTPUT, out);
                    if (vid) i.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 120);
                    i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(i, vid ? REQ_VIDEO : REQ_PHOTO);
                } catch (ActivityNotFoundException e) {
                    toast("לא נמצאה אפליקציית מצלמה");
                } catch (Exception e) {
                    toast("לא הצלחתי לפתוח: " + e.getMessage());
                }
            });
        }

        private boolean inMedia(File f) {
            try {
                return f.getCanonicalPath().startsWith(new File(getFilesDir(), "media").getCanonicalPath());
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void deleteFile(String path) {
            if (path == null || path.isEmpty()) return;
            File f = new File(path);
            if (inMedia(f)) f.delete();
        }

        @JavascriptInterface
        public void deleteRoom(String room) {
            File d = roomDir(room);
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            d.delete();
        }

        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "שיתוף חישוב"));
            });
        }

        @JavascriptInterface
        public void shareWithMedia(String text, String pathsJson) {
            runOnUiThread(() -> {
                try {
                    JSONArray a = new JSONArray(pathsJson);
                    ArrayList<Uri> uris = new ArrayList<>();
                    boolean img = false, vid = false;
                    for (int k = 0; k < a.length(); k++) {
                        File f = new File(a.getString(k));
                        if (!f.exists() || !inMedia(f)) continue;
                        uris.add(FileProvider.getUriForFile(MainActivity.this, AUTH, f));
                        if (f.getName().endsWith(".jpg")) img = true; else vid = true;
                    }
                    if (uris.isEmpty()) { share(text); return; }
                    Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    i.setType(img && vid ? "*/*" : img ? "image/*" : "video/*");
                    i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                    i.putExtra(Intent.EXTRA_TEXT, text);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "שיתוף חישוב עם מדיה"));
                } catch (Exception e) {
                    toast("השיתוף נכשל");
                }
            });
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("חישוב גז", text));
                Toast.makeText(MainActivity.this, "הועתק", Toast.LENGTH_SHORT).show();
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("(window.onBack&&window.onBack())?1:0", v -> {
            if (!"1".equals(v)) finish();
        });
    }
}
