package com.bloodframe.gallery;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import org.bloodlang.ui.BloodView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Ultra-thin Android host shell for Bloodframe (zero AndroidX/Compose/Kotlin stdlib). */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    static {
        System.loadLibrary("bloodframe");
    }

    private static native void nativeAttachActivity(MainActivity activity);
    private static native void nativeDetachActivity();

    // Java -> Blood (EV_EXTERNAL codes)
    private static final int EXT_PERMISSION = 1;
    private static final int EXT_MEDIA_LIST = 2;
    private static final int EXT_THUMB_ENCODED = 3;
    private static final int EXT_THUMB_RGBA = 4;
    private static final int EXT_FULL_ENCODED = 5;
    private static final int EXT_FULL_RGBA = 6;
    private static final int EXT_ACTION_RESULT = 7;
    private static final int EXT_VIDEO_STATE = 8;

    // Blood -> Java commands
    private static final int CMD_REQUEST_PERMISSION = 1;
    private static final int CMD_REFRESH_MEDIA = 2;
    private static final int CMD_LOAD_THUMB = 3;
    private static final int CMD_LOAD_FULL = 4;
    private static final int CMD_LOAD_EDIT_SOURCE = 5;
    private static final int CMD_TRASH_ITEMS = 6;
    private static final int CMD_DELETE_ITEMS = 7;
    private static final int CMD_SHARE_ITEMS = 8;
    private static final int CMD_SAVE_EDITED = 9;
    private static final int CMD_VIDEO_OPEN = 10;
    private static final int CMD_VIDEO_PLAY_PAUSE = 11;
    private static final int CMD_VIDEO_SEEK = 12;
    private static final int CMD_VIDEO_CLOSE = 13;

    private static final byte OP_TRASH = 1;
    private static final byte OP_RESTORE = 2;
    private static final byte OP_DELETE = 3;
    private static final byte OP_SAVE_EDITED = 4;

    private static final int REQ_MEDIA_PERM = 1001;
    private static final int REQ_MODIFY_MEDIA = 1002;
    private static final int MAX_ENCODED_THUMB_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENCODED_FULL_BYTES = 48 * 1024 * 1024;

    private BloodView bloodView;
    private SurfaceView videoSurface;
    private MediaPlayer mediaPlayer;
    private volatile long pendingVideoId = 0L;
    private boolean videoSurfaceReady = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioPool = Executors.newFixedThreadPool(2);
    // LIFO pool so newly scrolled-into-view thumbnails jump ahead of older offscreen ones.
    private final ExecutorService thumbPool = new ThreadPoolExecutor(
            4, 4, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingDeque<Runnable>() {
                @Override public boolean offer(Runnable r) { return offerFirst(r); }
            });
    private final java.util.concurrent.ConcurrentHashMap<Long, Boolean> mediaIsVideo =
            new java.util.concurrent.ConcurrentHashMap<>();

    private byte pendingOpCode = 0;
    private long[] pendingOpIds = new long[0];

    private final Runnable videoProgressTick = new Runnable() {
        @Override public void run() {
            if (mediaPlayer != null && mediaPlayer.isPlaying()) {
                postVideoState(true, mediaPlayer.getCurrentPosition(), mediaPlayer.getDuration());
                mainHandler.postDelayed(this, 250L);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        nativeAttachActivity(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        videoSurface = new SurfaceView(this);
        videoSurface.setVisibility(View.GONE);
        videoSurface.getHolder().addCallback(this);
        root.addView(videoSurface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        bloodView = new BloodView(this, BloodView.Blending.SRGB, BloodView.SurfaceMode.TRANSLUCENT);
        bloodView.setId(R.id.blood_view);
        bloodView.setDarkStatusBarIcons(false);
        root.addView(bloodView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        bloodView.post(() -> postPermission(hasMediaPermission()));
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mediaPlayer != null && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
            postVideoState(false, mediaPlayer.getCurrentPosition(), mediaPlayer.getDuration());
        }
        mainHandler.removeCallbacks(videoProgressTick);
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(videoProgressTick);
        releaseVideo();
        thumbPool.shutdownNow();
        ioPool.shutdownNow();
        nativeDetachActivity();
        super.onDestroy();
    }

    private boolean hasMediaPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMediaPermission() {
        if (hasMediaPermission()) {
            postPermission(true);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
            }, REQ_MEDIA_PERM);
        } else {
            requestPermissions(new String[] {
                    Manifest.permission.READ_EXTERNAL_STORAGE,
            }, REQ_MEDIA_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int reqCode, String[] perms, int[] results) {
        super.onRequestPermissionsResult(reqCode, perms, results);
        if (reqCode == REQ_MEDIA_PERM) {
            postPermission(hasMediaPermission());
        }
    }

    /** Called by Blood via gallery_bridge.c on the render thread. */
    @SuppressWarnings("unused")
    public void onBloodCommand(int code, byte[] payload) {
        if (payload == null) payload = new byte[0];
        final byte[] data = payload;
        switch (code) {
            case CMD_REQUEST_PERMISSION:
                runOnUiThread(this::requestMediaPermission);
                break;
            case CMD_REFRESH_MEDIA:
                ioPool.execute(this::queryAndPostMediaList);
                break;
            case CMD_LOAD_THUMB:
                if (data.length >= 12) {
                    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                    long id = bb.getLong();
                    int sizePx = bb.getInt();
                    thumbPool.execute(() -> loadAndPostThumb(id, sizePx));
                }
                break;
            case CMD_LOAD_FULL:
                if (data.length >= 12) {
                    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                    long id = bb.getLong();
                    int maxDim = bb.getInt();
                    ioPool.execute(() -> loadAndPostFull(id, maxDim));
                }
                break;
            case CMD_LOAD_EDIT_SOURCE:
                if (data.length >= 8) {
                    long id = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong();
                    ioPool.execute(() -> loadAndPostFull(id, 2048));
                }
                break;
            case CMD_TRASH_ITEMS:
                if (data.length >= 5) {
                    ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                    boolean toTrash = bb.get() != 0;
                    long[] ids = readIds(bb);
                    runOnUiThread(() -> requestTrash(ids, toTrash));
                }
                break;
            case CMD_DELETE_ITEMS:
                if (data.length >= 4) {
                    long[] ids = readIds(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN));
                    runOnUiThread(() -> requestDelete(ids));
                }
                break;
            case CMD_SHARE_ITEMS:
                if (data.length >= 4) {
                    long[] ids = readIds(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN));
                    runOnUiThread(() -> shareItems(ids));
                }
                break;
            case CMD_SAVE_EDITED:
                ioPool.execute(() -> saveEditedImage(data));
                break;
            case CMD_VIDEO_OPEN:
                if (data.length >= 8) {
                    long id = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong();
                    runOnUiThread(() -> openVideo(id));
                }
                break;
            case CMD_VIDEO_PLAY_PAUSE:
                if (data.length >= 1) {
                    boolean play = data[0] != 0;
                    runOnUiThread(() -> setVideoPlaying(play));
                }
                break;
            case CMD_VIDEO_SEEK:
                if (data.length >= 8) {
                    long pos = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong();
                    runOnUiThread(() -> seekVideo((int) Math.min(pos, Integer.MAX_VALUE)));
                }
                break;
            case CMD_VIDEO_CLOSE:
                runOnUiThread(this::releaseVideo);
                break;
            default:
                break;
        }
    }

    private void postPermission(boolean granted) {
        bloodView.postEvent(EXT_PERMISSION, new byte[] { (byte) (granted ? 1 : 0) });
    }

    private void queryAndPostMediaList() {
        if (!hasMediaPermission()) {
            postPermission(false);
            return;
        }
        ContentResolver cr = getContentResolver();
        Uri uri = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Files.getContentUri("external");

        List<String> cols = new ArrayList<>();
        cols.add(MediaStore.Files.FileColumns._ID);
        cols.add(MediaStore.Files.FileColumns.MEDIA_TYPE);
        cols.add(MediaStore.MediaColumns.WIDTH);
        cols.add(MediaStore.MediaColumns.HEIGHT);
        cols.add(MediaStore.MediaColumns.SIZE);
        cols.add(MediaStore.MediaColumns.DATE_MODIFIED);
        cols.add(MediaStore.Video.VideoColumns.DURATION);
        cols.add(MediaStore.MediaColumns.DISPLAY_NAME);
        cols.add(MediaStore.MediaColumns.MIME_TYPE);
        if (Build.VERSION.SDK_INT >= 29) {
            cols.add(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            cols.add(MediaStore.MediaColumns.IS_TRASHED);
        }
        String selection = MediaStore.Files.FileColumns.MEDIA_TYPE + "=? OR "
                + MediaStore.Files.FileColumns.MEDIA_TYPE + "=?";
        String[] selArgs = new String[] {
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE),
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO),
        };
        Cursor cursor;
        if (Build.VERSION.SDK_INT >= 30) {
            Bundle args = new Bundle();
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selArgs);
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
            cursor = cr.query(uri, cols.toArray(new String[0]), args, null);
        } else {
            cursor = cr.query(uri, cols.toArray(new String[0]), selection, selArgs,
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
        }

        if (cursor == null) return;
        mediaIsVideo.clear();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] header4 = new byte[4];
        bos.write(header4, 0, 4);
        int count = 0;
        try (Cursor c = cursor) {
            int iId = c.getColumnIndex(MediaStore.Files.FileColumns._ID);
            int iType = c.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE);
            int iW = c.getColumnIndex(MediaStore.MediaColumns.WIDTH);
            int iH = c.getColumnIndex(MediaStore.MediaColumns.HEIGHT);
            int iSize = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
            int iDate = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
            int iDur = c.getColumnIndex(MediaStore.Video.VideoColumns.DURATION);
            int iName = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
            int iMime = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
            int iAlb = Build.VERSION.SDK_INT >= 29 ? c.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME) : -1;
            int iTr = Build.VERSION.SDK_INT >= 30 ? c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED) : -1;

            ByteBuffer rec = ByteBuffer.allocate(42).order(ByteOrder.LITTLE_ENDIAN);
            while (c.moveToNext()) {
                long id = c.getLong(iId);
                boolean isVideo = c.getInt(iType) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                mediaIsVideo.put(id, isVideo);
                int w = iW >= 0 ? c.getInt(iW) : 0;
                int h = iH >= 0 ? c.getInt(iH) : 0;
                long size = iSize >= 0 ? c.getLong(iSize) : 0L;
                long dateSec = iDate >= 0 ? c.getLong(iDate) : 0L;
                long dur = iDur >= 0 ? c.getLong(iDur) : 0L;
                boolean trashed = iTr >= 0 && c.getInt(iTr) != 0;
                String name = safeStr(iName >= 0 ? c.getString(iName) : "");
                String album = safeStr(iAlb >= 0 ? c.getString(iAlb) : "");
                String mime = safeStr(iMime >= 0 ? c.getString(iMime) : (isVideo ? "video/mp4" : "image/jpeg"));

                rec.clear();
                rec.putLong(id);
                rec.put((byte) (isVideo ? 1 : 0));
                rec.putInt(w);
                rec.putInt(h);
                rec.putLong(size);
                rec.putLong(dateSec);
                rec.putLong(dur);
                rec.put((byte) (trashed ? 1 : 0));
                bos.write(rec.array(), 0, 42);
                writeStrU16(bos, name);
                writeStrU16(bos, album);
                writeStrU16(bos, mime);
                count++;
            }
        }
        byte[] out = bos.toByteArray();
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(0, count);
        bloodView.postEvent(EXT_MEDIA_LIST, out);
    }

    private Uri mediaUri(long id) {
        Uri collection = Boolean.TRUE.equals(mediaIsVideo.get(id))
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        return ContentUris.withAppendedId(collection, id);
    }

    private String queryMime(Uri uri) {
        try {
            String m = getContentResolver().getType(uri);
            return m != null ? m : "";
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static boolean bloodDecodesMime(String mime) {
        return "image/jpeg".equalsIgnoreCase(mime)
                || "image/png".equalsIgnoreCase(mime)
                || "image/webp".equalsIgnoreCase(mime)
                || "image/gif".equalsIgnoreCase(mime)
                || "image/bmp".equalsIgnoreCase(mime);
    }

    private void loadAndPostThumb(long id, int sizePx) {
        int safePx = Math.max(128, Math.min(sizePx, 240));
        Uri uri = mediaUri(id);
        Bitmap bmp = loadThumbnailBitmap(id, uri, safePx);
        if (bmp == null && !Boolean.TRUE.equals(mediaIsVideo.get(id))) {
            bmp = decodeScaledBitmap(uri, safePx);
        }
        if (bmp == null) {
            postEmptyThumb(id);
            return;
        }
        Bitmap square = centerCropSquare(bmp, safePx);
        if (square != bmp) bmp.recycle();
        if (square == null) {
            postEmptyThumb(id);
            return;
        }
        postBitmapRgba(EXT_THUMB_RGBA, id, square);
        square.recycle();
    }

    private void postEmptyThumb(long id) {
        byte[] out = new byte[16];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putLong(id).putInt(0).putInt(0);
        bloodView.postEvent(EXT_THUMB_RGBA, out);
    }

    private static Bitmap centerCropSquare(Bitmap src, int sizePx) {
        int sw = src.getWidth();
        int sh = src.getHeight();
        if (sw <= 0 || sh <= 0) return null;
        Bitmap dst = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(dst);
        canvas.drawColor(0xFF18181E);
        int side = Math.min(sw, sh);
        int sx = (sw - side) / 2;
        int sy = (sh - side) / 2;
        Rect srcRect = new Rect(sx, sy, sx + side, sy + side);
        Rect dstRect = new Rect(0, 0, sizePx, sizePx);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(src, srcRect, dstRect, paint);
        return dst;
    }

    private void loadAndPostFull(long id, int maxDim) {
        Uri uri = mediaUri(id);
        String mime = queryMime(uri);
        if (bloodDecodesMime(mime)) {
            byte[] raw = readUriBytes(uri, MAX_ENCODED_FULL_BYTES);
            if (raw != null && raw.length > 0) {
                ByteBuffer bb = ByteBuffer.allocate(8 + raw.length).order(ByteOrder.LITTLE_ENDIAN);
                bb.putLong(id);
                bb.put(raw);
                bloodView.postEvent(EXT_FULL_ENCODED, bb.array());
                return;
            }
        }
        Bitmap bmp = decodeScaledBitmap(uri, maxDim);
        if (bmp != null) {
            postBitmapRgba(EXT_FULL_RGBA, id, bmp);
            bmp.recycle();
        }
    }

    private Bitmap loadThumbnailBitmap(long id, Uri uri, int px) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                return getContentResolver().loadThumbnail(uri, new Size(px, px), null);
            }
            @SuppressWarnings("deprecation")
            Bitmap b = MediaStore.Images.Thumbnails.getThumbnail(
                    getContentResolver(), id, MediaStore.Images.Thumbnails.MINI_KIND, null);
            if (b != null) return b;
            @SuppressWarnings("deprecation")
            Bitmap v = MediaStore.Video.Thumbnails.getThumbnail(
                    getContentResolver(), id, MediaStore.Video.Thumbnails.MINI_KIND, null);
            return v;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Bitmap decodeScaledBitmap(Uri uri, int maxDim) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) return null;
                BitmapFactory.decodeStream(is, null, bounds);
            }
            int sample = 1;
            int longest = Math.max(bounds.outWidth, bounds.outHeight);
            while (longest / sample > maxDim * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) return null;
                return BitmapFactory.decodeStream(is, null, opts);
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private void postBitmapRgba(int eventCode, long id, Bitmap src) {
        Bitmap bmp = src.getConfig() == Bitmap.Config.ARGB_8888
                ? src
                : src.copy(Bitmap.Config.ARGB_8888, false);
        if (bmp == null) return;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int byteCount = w * h * 4;
        byte[] out = new byte[16 + byteCount];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(id);
        bb.putInt(w);
        bb.putInt(h);
        // On Android, Bitmap.Config.ARGB_8888 stores native RGBA_8888 byte order.
        bmp.copyPixelsToBuffer(ByteBuffer.wrap(out, 16, byteCount));
        if (bmp != src) bmp.recycle();
        bloodView.postEvent(eventCode, out);
    }

    private byte[] readUriBytes(Uri uri, int maxBytes) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) return null;
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Exception ignored) {
            return null;
        }
    }

    private void requestTrash(long[] ids, boolean toTrash) {
        if (ids.length == 0) return;
        byte op = toTrash ? OP_TRASH : OP_RESTORE;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                PendingIntent pi = MediaStore.createTrashRequest(
                        getContentResolver(), toUriList(ids), toTrash);
                pendingOpCode = op;
                pendingOpIds = ids;
                startIntentSenderForResult(pi.getIntentSender(), REQ_MODIFY_MEDIA, null, 0, 0, 0);
            } catch (Exception e) {
                postActionResult(op, false, ids, e.getMessage());
            }
        } else {
            postActionResult(op, false, ids, "La papelera requiere Android 11+");
        }
    }

    private void requestDelete(long[] ids) {
        if (ids.length == 0) return;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(
                        getContentResolver(), toUriList(ids));
                pendingOpCode = OP_DELETE;
                pendingOpIds = ids;
                startIntentSenderForResult(pi.getIntentSender(), REQ_MODIFY_MEDIA, null, 0, 0, 0);
            } catch (Exception e) {
                postActionResult(OP_DELETE, false, ids, e.getMessage());
            }
        } else {
            ioPool.execute(() -> {
                int removed = 0;
                for (long id : ids) {
                    try {
                        removed += getContentResolver().delete(mediaUri(id), null, null);
                    } catch (Exception ignored) {
                    }
                }
                postActionResult(OP_DELETE, removed > 0, ids, "");
            });
        }
    }

    @Override
    protected void onActivityResult(int reqCode, int resultCode, Intent data) {
        super.onActivityResult(reqCode, resultCode, data);
        if (reqCode == REQ_MODIFY_MEDIA && pendingOpCode != 0) {
            boolean ok = resultCode == Activity.RESULT_OK;
            postActionResult(pendingOpCode, ok, pendingOpIds, ok ? "" : "Cancelado");
            pendingOpCode = 0;
            pendingOpIds = new long[0];
        }
    }

    private void shareItems(long[] ids) {
        if (ids.length == 0) return;
        Intent intent;
        if (ids.length == 1) {
            Uri uri = mediaUri(ids[0]);
            intent = new Intent(Intent.ACTION_SEND);
            intent.setType(queryMime(uri).isEmpty() ? "*/*" : queryMime(uri));
            intent.putExtra(Intent.EXTRA_STREAM, uri);
        } else {
            ArrayList<Uri> uris = new ArrayList<>(ids.length);
            for (long id : ids) uris.add(mediaUri(id));
            intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
            intent.setType("*/*");
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, "Compartir"));
        } catch (Exception ignored) {
        }
    }

    private void saveEditedImage(byte[] data) {
        if (data.length < 10) {
            postActionResult(OP_SAVE_EDITED, false, new long[0], "Payload inválido");
            return;
        }
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        long origId = bb.getLong();
        int nameLen = bb.getShort() & 0xFFFF;
        if (10 + nameLen > data.length) {
            postActionResult(OP_SAVE_EDITED, false, new long[] { origId }, "Nombre inválido");
            return;
        }
        String name = new String(data, 10, nameLen, StandardCharsets.UTF_8);
        int jpegOff = 10 + nameLen;
        int jpegLen = data.length - jpegOff;

        ContentResolver cr = getContentResolver();
        ContentValues vals = new ContentValues();
        vals.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        vals.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= 29) {
            vals.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Bloodframe");
            vals.put(MediaStore.MediaColumns.IS_PENDING, 1);
        }
        Uri outUri = null;
        try {
            outUri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, vals);
            if (outUri == null) throw new IllegalStateException("MediaStore insert falló");
            try (OutputStream os = cr.openOutputStream(outUri)) {
                if (os == null) throw new IllegalStateException("openOutputStream falló");
                os.write(data, jpegOff, jpegLen);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(outUri, done, null, null);
            }
            postActionResult(OP_SAVE_EDITED, true, new long[] { origId }, "");
        } catch (Exception e) {
            if (outUri != null) {
                try { cr.delete(outUri, null, null); } catch (Exception ignored) {}
            }
            postActionResult(OP_SAVE_EDITED, false, new long[] { origId }, e.getMessage());
        }
    }

    private void openVideo(long id) {
        releaseVideo();
        pendingVideoId = id;
        videoSurface.setVisibility(View.VISIBLE);
        if (videoSurfaceReady) {
            startVideoPlayer(id);
        }
    }

    private void startVideoPlayer(long id) {
        try {
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setDisplay(videoSurface.getHolder());
            mediaPlayer.setDataSource(this, mediaUri(id));
            mediaPlayer.setOnPreparedListener(mp -> {
                mp.start();
                postVideoState(true, 0, mp.getDuration());
                mainHandler.postDelayed(videoProgressTick, 250L);
            });
            mediaPlayer.setOnCompletionListener(mp -> {
                postVideoState(false, mp.getDuration(), mp.getDuration());
                mainHandler.removeCallbacks(videoProgressTick);
            });
            mediaPlayer.prepareAsync();
        } catch (Exception ignored) {
            releaseVideo();
        }
    }

    private void setVideoPlaying(boolean play) {
        if (mediaPlayer == null) return;
        try {
            if (play) {
                mediaPlayer.start();
                mainHandler.postDelayed(videoProgressTick, 250L);
            } else {
                mediaPlayer.pause();
                mainHandler.removeCallbacks(videoProgressTick);
            }
            postVideoState(play, mediaPlayer.getCurrentPosition(), mediaPlayer.getDuration());
        } catch (IllegalStateException ignored) {
        }
    }

    private void seekVideo(int posMs) {
        if (mediaPlayer == null) return;
        try {
            mediaPlayer.seekTo(posMs);
            postVideoState(mediaPlayer.isPlaying(), posMs, mediaPlayer.getDuration());
        } catch (IllegalStateException ignored) {
        }
    }

    private void releaseVideo() {
        pendingVideoId = 0L;
        mainHandler.removeCallbacks(videoProgressTick);
        if (mediaPlayer != null) {
            try { mediaPlayer.release(); } catch (Exception ignored) {}
            mediaPlayer = null;
        }
        if (videoSurface != null) {
            videoSurface.setVisibility(View.GONE);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        videoSurfaceReady = true;
        if (pendingVideoId != 0L && mediaPlayer == null) {
            startVideoPlayer(pendingVideoId);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        videoSurfaceReady = false;
        if (mediaPlayer != null) {
            try { mediaPlayer.release(); } catch (Exception ignored) {}
            mediaPlayer = null;
        }
    }

    private void postVideoState(boolean playing, long posMs, long durMs) {
        byte[] out = new byte[17];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        bb.put((byte) (playing ? 1 : 0));
        bb.putLong(Math.max(0L, posMs));
        bb.putLong(Math.max(0L, durMs));
        bloodView.postEvent(EXT_VIDEO_STATE, out);
    }

    private void postActionResult(byte op, boolean ok, long[] ids, String msg) {
        byte[] mBytes = safeStr(msg).getBytes(StandardCharsets.UTF_8);
        int mLen = Math.min(mBytes.length, 65535);
        ByteBuffer bb = ByteBuffer.allocate(6 + ids.length * 8 + 2 + mLen).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(op);
        bb.put((byte) (ok ? 1 : 0));
        bb.putInt(ids.length);
        for (long id : ids) bb.putLong(id);
        bb.putShort((short) mLen);
        bb.put(mBytes, 0, mLen);
        bloodView.postEvent(EXT_ACTION_RESULT, bb.array());
    }

    private List<Uri> toUriList(long[] ids) {
        List<Uri> out = new ArrayList<>(ids.length);
        for (long id : ids) out.add(mediaUri(id));
        return out;
    }

    private static long[] readIds(ByteBuffer bb) {
        int count = Math.max(0, Math.min(bb.getInt(), 100000));
        long[] ids = new long[count];
        for (int i = 0; i < count && bb.remaining() >= 8; i++) ids[i] = bb.getLong();
        return ids;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static void writeStrU16(ByteArrayOutputStream bos, String s) {
        byte[] b = safeStr(s).getBytes(StandardCharsets.UTF_8);
        int len = Math.min(b.length, 65535);
        bos.write(len & 0xFF);
        bos.write((len >> 8) & 0xFF);
        bos.write(b, 0, len);
    }
}
