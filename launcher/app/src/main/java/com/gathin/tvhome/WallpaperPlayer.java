package com.gathin.tvhome;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Displays and rotates a theme's local wallpaper images while Home is visible. */
final class WallpaperPlayer {
    private final FrameLayout root;
    /** The picture; with a wallpaper motion, the still cover over the wave while that has no frame on screen. */
    private final ImageView image;
    /** The next picture, faded in over {@link #image}; null when the theme cuts instead of fading. */
    private final ImageView incoming;
    /** The moving wallpaper (wallpaper_motion_wave), under {@link #image}; null for still pictures. */
    private WallpaperWave wave;
    private final int backgroundColor;
    private final List<File> files;
    private final long interval;
    private final long fade;
    private final String order;
    private final SharedPreferences preferences;
    private final SharedPreferences settings;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final Random random = new Random();
    private final int width;
    /** config wallpaper_true_color: ARGB_8888 instead of RGB_565. */
    private final Bitmap.Config bitmapConfig;
    private final int height;
    /** wallpaper_dim as an ARGB black, painted into each picture once instead of a full-screen shade view. */
    private final int dimColor;
    /** The picture on screen (with the wave, the one it shows, for the cover); a still one is released once replaced. */
    private Bitmap current;
    private boolean active;
    private boolean closed;
    private boolean loading;
    private ValueAnimator fading;
    private String displayed = "";
    /** The picture a wave crossfade is heading to, until it shows alone. */
    private Bitmap fadingTo;
    /** The rotation's last picture and change time, saved when Home pauses rather than at every change. */
    private String imageName;
    private long changedAt;
    private boolean unsaved;
    /** The rotation keeps its own time, so intervals shorter than Home's minute tick work. */
    private final Runnable tick = this::update;
    /** wallpaper_captions: the shown picture's name from wallpapers/captions.txt; null when off or there are none. */
    private final TextView caption;
    private final Map<String, String> names;
    /** The grid is scrolled away from the dock, so the caption is faded out (scrolledAway). */
    private boolean captionAway;
    /** wallpaper_moods: the collection's groups by time of day; empty rotates through all of it. */
    private final Map<String, Set<String>> moods;
    /** config.xml latitude and longitude for the sun's times, and today's {sunrise, sunset} once worked out. */
    private final String latitude, longitude;
    private LocalDate sunDay;
    private int[] sun;

    WallpaperPlayer(Context context, FrameLayout root, Config config) {
        this.root = root;
        backgroundColor = config.backgroundColor;
        files = new ArrayList<>(config.wallpapers);
        interval = config.wallpaperRotationSeconds * 1000L;
        // Ends at least a second before the next tick, so every picture is seen whole for a moment.
        fade = config.animations && !config.reducedMotion
                ? Math.min(config.wallpaperFadeSeconds * 1000L, interval - 1000) : 0;
        boolean shown = config.wallpaperEnabled && !files.isEmpty();
        boolean motion = shown && config.wallpaperWave && config.animations && !config.reducedMotion
                && ValueAnimator.areAnimatorsEnabled();
        bitmapConfig = config.wallpaperTrueColor ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
        // The dim is painted into the picture (decode), so no full-screen shade layer is drawn on every frame.
        // The wave dims in its own shader instead, and its cover with a colour filter.
        dimColor = !motion && config.wallpaperDim > 0 ? (config.wallpaperDim * 255 / 100) << 24 : 0;
        order = config.wallpaperOrder;
        preferences = context.getSharedPreferences("wallpaper_rotation", Context.MODE_PRIVATE);
        moods = config.wallpaperMoods;
        latitude = moods.isEmpty() ? "" : context.getString(R.string.latitude);
        longitude = moods.isEmpty() ? "" : context.getString(R.string.longitude);
        // Playback state belongs to one collection. Changing the collection starts from its first
        // picture instead of resuming a filename that belonged to the previous one.
        String collection = collectionKey(files);
        if (!collection.equals(preferences.getString("collection", ""))) {
            preferences.edit().putString("collection", collection)
                    .remove("image").remove("changed").apply();
        }
        imageName = preferences.getString("image", "");
        changedAt = preferences.getLong("changed", 0);
        settings = context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        // The wave renders small and the display scales it up: its pictures need no more pixels than that.
        width = motion ? WallpaperWave.RENDER_WIDTH : metrics.widthPixels;
        height = motion ? Math.round((float) WallpaperWave.RENDER_WIDTH * metrics.heightPixels / metrics.widthPixels)
                : metrics.heightPixels;
        image = picture(context);
        names = config.wallpaperCaptions && shown
                ? WallpaperCaptions.read(files.get(0).getParentFile()) : Collections.emptyMap();
        caption = names.isEmpty() ? null : makeCaption(context, root);
        // A second full-screen view only for a fading rotation: it is overdraw on 1 GB TVs, and stays GONE between fades.
        boolean fades = shown && !motion && fade > 0 && files.size() > 1;
        incoming = fades ? picture(context) : null;
        if (motion) {
            wave = new WallpaperWave(context, height, config.wallpaperDim, config.wallpaperWaveStrength,
                    config.wallpaperWaveSpeed, this::onWaveDrawn);
        }
        if (shown) {
            int index = 0;
            if (wave != null) root.addView(wave, index++, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(image, index++, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            if (incoming != null) {
                incoming.setVisibility(View.GONE);
                root.addView(incoming, index++, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            if (wave != null) {
                // The cover looks like a still frame of the wave: the same zoom, and the dim the wave draws itself.
                image.setScaleX(wave.zoom);
                image.setScaleY(wave.zoom);
                if (config.wallpaperDim > 0) {
                    image.setColorFilter((config.wallpaperDim * 255 / 100) << 24, PorterDuff.Mode.SRC_ATOP);
                }
            }
            showFirst();
            if (wave != null && current == null) {
                // Nothing could be decoded: the wave's surface would show black instead of the theme's colour.
                root.removeView(wave);
                wave = null;
            }
        }
    }

    private static ImageView picture(Context context) {
        ImageView view = new ImageView(context);
        view.setScaleType(ImageView.ScaleType.CENTER_CROP);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    /**
     * The picture Home opens with is decoded right here, on the main thread, as the single wallpaper always was:
     * Home's first frame already has it instead of drawing the plain colour and the picture popping in later.
     * Only the later changes of a rotation decode in the background.
     */
    private void showFirst() {
        String previous = imageName;
        List<File> playable = playable();
        File first = WallpaperRotation.find(playable, previous);
        if (first == null) first = WallpaperRotation.pick(playable, previous, order, random);
        while (first != null) {
            Bitmap bitmap = decode(first);
            if (bitmap != null) {
                show(bitmap);
                // The picture covers the whole screen: the root's plain colour under it is overdraw.
                root.setBackground(null);
                displayed = first.getName();
                showCaption(false);
                if (!displayed.equals(previous)) {
                    imageName = displayed;
                    changedAt = System.currentTimeMillis();
                    unsaved = true;
                    save();
                }
                return;
            }
            files.remove(first);   // unreadable or over 4K: try another, or keep the plain colour
            playable = playable();
            first = WallpaperRotation.pick(playable, previous, order, random);
        }
    }

    void start() {
        active = true;
        if (wave != null) {
            // Each start builds a new GL context. Cleared by its first frame; still set when Home next starts, the
            // wave took Home down, and it stays off.
            settings.edit().putBoolean(Config.MOTION_PENDING_KEY, true).commit();
            wave.reportNextFrame();   // the cover stays until the wave is on screen
            wave.play();
        }
        update();
    }

    void stop() {
        active = false;
        root.removeCallbacks(tick);
        finishFade();   // Home is hidden: land on the new picture instead of fading unseen
        save();
        if (wave != null) {
            // Home can stay in sight while paused (a panel over it), and the wave's surface comes back black.
            image.setImageBitmap(current);
            image.setVisibility(View.VISIBLE);
            wave.pause();
            // The GL thread has stopped without taking Home down, even if it drew no frame.
            settings.edit().remove(Config.MOTION_PENDING_KEY).apply();
        }
    }

    /** Drops the wallpaper texture when Home is hidden and Android asks the process to free memory. */
    void releaseForMemoryPressure() {
        if (current == null) return;
        image.setImageDrawable(null);
        // The renderer may still have a queued frame that references this hardware bitmap. Drop our references and
        // let Android reclaim its native buffer after rendering releases it instead of recycling it mid-frame.
        current = null;
        displayed = "";
        root.setBackgroundColor(backgroundColor);
    }

    /** The pictures the rotation picks from now: wallpaper_moods' group for the time of day, or the whole collection. */
    private List<File> playable() {
        if (moods.isEmpty()) return files;
        LocalDateTime now = LocalDateTime.now();
        if (!now.toLocalDate().equals(sunDay)) {
            sunDay = now.toLocalDate();
            sun = WallpaperMood.sun(sunDay, latitude, longitude, ZoneId.systemDefault());
        }
        return WallpaperMood.select(files, moods, WallpaperMood.timeOfDay(now.getHour() * 60 + now.getMinute(), sun[0], sun[1]));
    }

    void close() {
        active = false;
        closed = true;
        root.removeCallbacks(tick);
        finishFade();
        save();
        if (wave != null) wave.pause();
        decoder.shutdownNow();
    }

    private void onWaveDrawn() {
        settings.edit().remove(Config.MOTION_PENDING_KEY).apply();
        if (!active) return;
        image.setVisibility(View.GONE);
        image.setImageDrawable(null);
    }

    void update() {
        // A decode in progress books the next tick itself.
        if (!active || closed || loading || files.isEmpty()) return;
        // A fade the TV's animator scale stretched past the interval: finish it, or this tick is lost.
        finishFade();
        root.removeCallbacks(tick);
        String previous = imageName;
        // A picture outside the time of day's group (the group changed) is replaced at once, not after the interval.
        List<File> playable = playable();
        File selected = WallpaperRotation.find(playable, previous);
        long changed = changedAt;
        // Stored as the change time below, so the next tick, one interval on, finds it due.
        long now = System.currentTimeMillis();
        if (selected == null || WallpaperRotation.due(changed, now, interval)) {
            selected = WallpaperRotation.pick(playable, previous, order, random);
        }
        if (selected == null || selected.getName().equals(displayed)) {
            if (interval > 0) root.postDelayed(tick, WallpaperRotation.wait(changed, now, interval));
            return;
        }
        File next = selected;
        loading = true;
        decoder.execute(() -> {
            Bitmap bitmap = decode(next);
            root.post(() -> {
                loading = false;
                if (closed || !active) {
                    if (bitmap != null) bitmap.recycle();
                    return;
                }
                if (bitmap == null) {
                    files.remove(next);
                    Log.w("TvHome.Wallpaper", "Skipping unreadable image: " + next.getName());
                    update();
                    return;
                }
                show(bitmap);
                displayed = next.getName();
                showCaption(true);
                if (!displayed.equals(previous) || changed == 0) {
                    // Saved when Home pauses: no flash write every rotation.
                    imageName = displayed;
                    changedAt = now;
                    unsaved = true;
                }
                if (interval > 0) root.postDelayed(tick, interval);
            });
        });
    }

    /**
     * Puts a picture on screen: on the wave, cut, or crossfaded. A still picture's predecessor is released after a
     * frame has drawn the new one; the wave's are left to the GC, as its GL thread may still be reading them.
     */
    private void show(Bitmap bitmap) {
        // The wallpaper covers the whole root; avoid drawing the fallback colour under it.
        root.setBackground(null);
        if (wave != null) {
            // No fade from nothing: the first picture, or the first after releaseForMemoryPressure.
            if (fade == 0 || current == null) {
                wave.show(bitmap);
                settle(bitmap);
            } else {
                // The wave times the crossfade on its own frames: no animator wakes the main thread every vsync.
                fadingTo = bitmap;
                wave.fadeTo(bitmap, fade, () -> landFade(bitmap));
            }
            return;
        }
        Bitmap old = current;
        current = bitmap;
        if (incoming == null || old == null) {
            image.setImageBitmap(bitmap);
            release(old, bitmap);
            return;
        }
        incoming.setImageBitmap(bitmap);
        incoming.setAlpha(0f);
        incoming.setVisibility(View.VISIBLE);
        fading = ValueAnimator.ofFloat(0f, 1f);
        fading.setDuration(fade);
        fading.setInterpolator(new AccelerateDecelerateInterpolator());
        fading.addUpdateListener(animation ->
                incoming.setAlpha(WallpaperRotation.fadeAlpha(animation.getAnimatedFraction())));
        fading.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                fading = null;
                // The bottom view takes the new picture and the top one goes away in the same frame, so nothing
                // shows the change, and between fades only one full-screen picture is drawn.
                image.setImageBitmap(bitmap);
                incoming.setVisibility(View.GONE);
                incoming.setImageDrawable(null);
                release(old, bitmap);
            }
        });
        fading.start();
    }

    private void release(Bitmap old, Bitmap now) {
        if (old != null && old != now) image.postDelayed(old::recycle, 500);
    }

    /** Lands a crossfade in progress on its new picture now. */
    private void finishFade() {
        if (fading != null) fading.end();
        if (fadingTo != null) {
            wave.finishFade();
            landFade(fadingTo);
        }
    }

    /** The wave's crossfade to {@code bitmap} is over, by itself or by finishFade, whichever comes first. */
    private void landFade(Bitmap bitmap) {
        if (fadingTo != bitmap) return;
        fadingTo = null;
        settle(bitmap);
    }

    private void save() {
        if (!unsaved) return;
        unsaved = false;
        preferences.edit().putString("image", imageName).putLong("changed", changedAt).apply();
    }

    /** The wave now shows {@code bitmap}; a cover in sight follows it. */
    private void settle(Bitmap bitmap) {
        current = bitmap;
        if (image.getVisibility() == View.VISIBLE) image.setImageBitmap(bitmap);
    }

    /**
     * Small light text under the top-right buttons, above everything else and never focusable. It sits a gap
     * below the buttons' row rather than flush against it; the offset is fixed, so a taller top bar (font scale,
     * an extra date line) eats into that gap — and it has to stay clear of the clock block and of the tiles.
     */
    private static TextView makeCaption(Context context, FrameLayout root) {
        float dp = context.getResources().getDisplayMetrics().density;
        TextView text = new TextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        text.setTextColor(0xD9FFFFFF);
        text.setShadowLayer(6 * dp, 0, dp, 0xCC000000);
        // Room for the shadow (6 dp of blur, 1 dp down) inside the view: Home's root, and the layer a fade draws
        // through, cut everything at the view's edges, which left a hard-edged dark box around the text. The
        // margins below take the padding back, so the text stays where it was.
        int pad = Math.round(8 * dp);
        text.setPadding(pad, pad, pad, pad);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        text.setMaxWidth(Math.round(520 * dp) + 2 * pad);
        text.setFocusable(false);
        text.setAlpha(0f);
        try {
            text.setTypeface(UiFont.get(context, R.string.font_regular));
        } catch (Exception ignored) {
            // the system font is fine
        }
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        params.topMargin = Math.round(137 * dp) - pad;
        params.setMarginEnd(Math.round(62 * dp) - pad);
        // In a holder of its own, so scrolling can fade it (scrolledAway) without fighting the picture-change fade.
        FrameLayout holder = new FrameLayout(context);
        holder.addView(text, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(holder, params);
        return text;
    }

    /**
     * Home scrolled away from the dock (true) or back to it (false). The caption sits on the screen, not in the
     * grid, so rows scrolled up under it would put the text over the tiles: it fades out while the grid is scrolled.
     */
    void scrolledAway(boolean away) {
        if (caption == null || away == captionAway) return;
        captionAway = away;
        View holder = (View) caption.getParent();
        holder.animate().cancel();
        holder.animate().alpha(away ? 0f : 1f).setDuration(away ? 150 : 300).start();
    }

    /** The displayed picture's name, faded across a change; a picture without a name hides the caption. */
    private void showCaption(boolean fade) {
        if (caption == null) return;
        String name = names.get(displayed);
        caption.animate().cancel();
        if (name == null) {
            caption.setAlpha(0f);
            return;
        }
        caption.setContentDescription(name);
        if (!fade || caption.getAlpha() == 0f) {
            caption.setText(name);
            caption.setAlpha(1f);
            return;
        }
        caption.animate().alpha(0f).setDuration(250).withEndAction(() -> {
            caption.setText(name);
            caption.animate().alpha(1f).setDuration(350).start();
        }).start();
    }

    /** Names plus sizes: enough to notice a different collection without hashing every image. */
    private static String collectionKey(List<File> images) {
        StringBuilder key = new StringBuilder();
        for (File file : images) key.append(file.getName()).append(':').append(file.length()).append(';');
        return key.toString();
    }

    private Bitmap decode(File file) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), options);
            int width = options.outWidth, height = options.outHeight;
            if (width <= 0 || height <= 0) return null;
            int sample = WallpaperSize.sampleSize(width, height, this.width, this.height);
            if (!WallpaperSize.accepted(width / sample, height / sample)) return null;
            options.inJustDecodeBounds = false;
            options.inSampleSize = sample;
            int[] scale = WallpaperSize.coverScale(width / sample, height / sample, this.width, this.height);
            if (scale != null) {
                options.inScaled = true;
                options.inDensity = scale[0];
                options.inTargetDensity = scale[1];
            }
            options.inPreferredConfig = bitmapConfig;
            // Into sRGB once, here. A photo with an Adobe RGB or Display P3 profile otherwise keeps that colour space
            // and the GPU converts the full-screen picture on every frame: ~90% late frames on a MiTV-MOOQ1 (Mali,
            // Android 10) against 0% for the same picture without the profile.
            options.inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB);
            options.inMutable = dimColor != 0;
            Bitmap decoded = BitmapFactory.decodeFile(file.getPath(), options);
            if (decoded == null) return null;
            if (dimColor != 0) new Canvas(decoded).drawColor(dimColor);
            // The wave uploads its pictures itself (GLUtils.texImage2D), which cannot read a HARDWARE bitmap.
            if (wave != null) return decoded;
            // One copy in GPU memory instead of a software bitmap plus its texture; the decode stays off the UI
            // thread for rotations, and Home's return no longer uploads 4-8 MB to the GPU.
            Bitmap gpu = decoded.copy(Bitmap.Config.HARDWARE, false);
            if (gpu == null) return decoded;
            decoded.recycle();
            return gpu;
        } catch (Exception | OutOfMemoryError failure) {
            return null;
        }
    }
}
