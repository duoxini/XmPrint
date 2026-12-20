package io.github.dx.xmprint;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.text.TextUtils;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Replaces only PhotoPickLoader.g(Context), retaining its existing worker and aggregation. */
final class PhotoLoadOptimizer {
    private static final String LOADER = "com.hannto.photopick.PhotoPickLoader";
    private static final String PHOTO = "com.hannto.photopick.entity.PhotoBean";
    private static final String PICK_ARGS = "com.hannto.comres.entity.arguments.PickPhotoEntity";
    private static final String[] PROJECTION = {"_data", "_size", "_id", "date_modified"};
    private static final String SELECTION = "(mime_type=? or mime_type=? or mime_type=? or mime_type=? or mime_type=?) and _size>0";
    private static final String[] MIME_TYPES = {
            "image/jpeg", "image/jpg", "image/png", "image/heif", "image/heic"
    };
    private static final String ORDER = "date_modified DESC";
    private static final Uri MEDIA_URI = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private static volatile HookHandle hookHandle;

    private PhotoLoadOptimizer() { }

    static void install(XposedModule module, RuntimeState state, ClassLoader loader) {
        state.guard("photo-load-install", () -> {
            try {
                Contract contract = Contract.resolve(loader);
                hookHandle = module.hook(contract.load)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            long started = android.os.SystemClock.elapsedRealtimeNanos();
                            Metrics metrics = new Metrics();
                            try {
                                ScanResult result = scan(chain.getThisObject(),
                                        (Context) chain.getArg(0), contract, metrics);
                                if (result == ScanResult.EMPTY) {
                                    invokeEmptyCallback(chain.getThisObject(), contract);
                                } else {
                                    // k() owns its own exception handling and callback behavior.
                                    contract.aggregate.invoke(chain.getThisObject());
                                }
                                return null;
                            } catch (ScanFailure failure) {
                                clearPartial(chain.getThisObject(), contract);
                                state.info("photo-load", "scan failed; falling back to original g"
                                        + " error=" + failure.getCause().getClass().getSimpleName());
                                return chain.proceed();
                            } finally {
                                metrics.totalNanos = android.os.SystemClock.elapsedRealtimeNanos() - started;
                                state.info("photo-load-metrics", metrics.describe());
                            }
                        });
                state.info("photo-load-install", "success");
            } catch (ReflectiveOperationException | RuntimeException e) {
                state.info("photo-load-install", "disabled contract=" + e.getClass().getSimpleName());
            }
        });
    }

    private static ScanResult scan(Object target, Context context, Contract c, Metrics m)
            throws ScanFailure {
        Cursor cursor = null;
        long scanStarted = android.os.SystemClock.elapsedRealtimeNanos();
        try {
            SimpleDateFormat format = (SimpleDateFormat) c.format.get(target);
            Calendar dateCalendar = (Calendar) format.getCalendar().clone();
            Calendar nowCalendar = (Calendar) dateCalendar.clone();
            nowCalendar.setTime(new Date());
            int nowYear = nowCalendar.get(Calendar.YEAR);
            int nowDay = nowCalendar.get(Calendar.DAY_OF_YEAR);
            long todayKey = dateKey(nowYear, nowDay);
            // Match PhotoPickUtils.i(): it requires the same year, so Jan 1 has no
            // "yesterday" bucket for a Dec 31 photograph.
            long yesterdayKey = nowDay == 1 ? Long.MIN_VALUE : dateKey(nowYear, nowDay - 1);
            String currentPrefix = format.format(new Date()).substring(0, 5);
            boolean chinese = (Boolean) c.languageChinese.invoke(null);
            @SuppressWarnings("unchecked")
            HashMap<String, ArrayList<Object>> groups = (HashMap<String, ArrayList<Object>>) c.groups.get(target);

            long queryStarted = android.os.SystemClock.elapsedRealtimeNanos();
            cursor = context.getContentResolver().query(
                    MEDIA_URI, PROJECTION, SELECTION, MIME_TYPES, ORDER);
            m.queryNanos = android.os.SystemClock.elapsedRealtimeNanos() - queryStarted;
            if (cursor == null) throw new IllegalStateException("null media cursor");
            int pathColumn = cursor.getColumnIndex("_data");
            int sizeColumn = cursor.getColumnIndex("_size");
            int idColumn = cursor.getColumnIndex("_id");
            int modifiedColumn = cursor.getColumnIndex("date_modified");
            if (pathColumn < 0 || sizeColumn < 0 || idColumn < 0 || modifiedColumn < 0) {
                throw new IllegalStateException("required media column missing");
            }

            HashMap<Long, String> dayStrings = new HashMap<>();
            String previousTime = null;
            while (cursor.moveToNext()) {
                m.rows++;
                String rawPath = cursor.getString(pathColumn);
                int size = cursor.getInt(sizeColumn);
                String rowId = cursor.getString(idColumn);
                if (TextUtils.isEmpty(rawPath)) continue;
                String path = Uri.parse(rawPath).getPath();
                Uri imageUri = Uri.withAppendedPath(MEDIA_URI, rowId);
                if (TextUtils.isEmpty(path)) continue;

                // MediaStore supplies the gallery index. Checking every path through
                // FUSE costs seconds for large libraries. The official selection flow
                // still checks chosen files via PhotoPickUtils.e()/d() before use.

                String folder = new File(path).getParentFile().getName();
                long modified = cursor.getLong(modifiedColumn);
                dateCalendar.setTimeInMillis(modified * 1000L);
                long dayKey = dateKey(dateCalendar.get(Calendar.YEAR),
                        dateCalendar.get(Calendar.DAY_OF_YEAR));
                String dateText = dayStrings.get(dayKey);
                if (dateText == null) {
                    dateText = format.format(new Date(modified * 1000L));
                    if (dateText.startsWith(currentPrefix)) dateText = dateText.substring(5);
                    dayStrings.put(dayKey, dateText);
                }
                String time = dayKey == todayKey
                        ? (chinese ? "今天" : "Today")
                        : dayKey == yesterdayKey
                                ? (chinese ? "昨天" : "Yesterday") : dateText;

                @SuppressWarnings("unchecked")
                ArrayList<Object> album = groups.get(folder);
                if (album == null) {
                    album = new ArrayList<>();
                    groups.put(folder, album);
                }
                Object photo = c.photoConstructor.newInstance(false, "");
                c.setImagePath.invoke(photo, path);
                c.setImageUri.invoke(photo, imageUri);
                c.setModified.invoke(photo, modified);
                c.setSize.invoke(photo, size);
                c.setTime.invoke(photo, time);
                if (album.isEmpty() || !time.equals(previousTime)) {
                    Object header = c.photoConstructor.newInstance(true, time);
                    c.setTime.invoke(header, time);
                    album.add(header);
                }
                c.setPosition.invoke(photo, album.size());
                album.add(photo);
                int count = (Integer) c.getCounts.invoke(album.get(0));
                c.setCounts.invoke(album.get(0), count + 1);
                previousTime = time;
            }
            cursor.close();
            cursor = null;
            m.scanNanos = android.os.SystemClock.elapsedRealtimeNanos() - scanStarted;
            return m.rows == 0 ? ScanResult.EMPTY : ScanResult.COMPLETE;
        } catch (Exception | LinkageError e) {
            m.scanNanos = android.os.SystemClock.elapsedRealtimeNanos() - scanStarted;
            Throwable cause = e;
            if (e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getCause() != null) {
                cause = ((java.lang.reflect.InvocationTargetException) e).getCause();
                if (cause instanceof Error && !(cause instanceof LinkageError)) throw (Error) cause;
            }
            throw new ScanFailure(cause);
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (RuntimeException ignored) { }
            }
        }
    }

    private static void invokeEmptyCallback(Object target, Contract c) throws Exception {
        try {
            Object listener = c.listener.get(target);
            if (listener != null) c.listenerEmpty.invoke(listener);
        } catch (Exception e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) e).getCause() : e;
            if (cause instanceof Error) throw (Error) cause;
            Object listener = c.listener.get(target);
            if (listener != null) c.listenerError.invoke(listener,
                    cause.getMessage() == null ? "" : cause.getMessage());
        }
    }

    private static void clearPartial(Object target, Contract c) {
        try { ((Map<?, ?>) c.groups.get(target)).clear(); } catch (Exception ignored) { }
        try { ((List<?>) c.albums.get(target)).clear(); } catch (Exception ignored) { }
    }

    private static long dateKey(int year, int day) {
        return (((long) year) << 32) | (day & 0xffffffffL);
    }

    private enum ScanResult { EMPTY, COMPLETE }

    private static final class ScanFailure extends Exception {
        ScanFailure(Throwable cause) { super(cause); }
    }

    private static final class Metrics {
        long totalNanos;
        long queryNanos;
        long scanNanos;
        int rows;

        String describe() {
            return "total_ms=" + ms(totalNanos) + " query_ms=" + ms(queryNanos)
                    + " scan_ms=" + ms(scanNanos)
                    + " rows=" + rows;
        }

        private static long ms(long nanos) { return nanos / 1_000_000L; }
    }

    private static final class Contract {
        final Method load;
        final Method aggregate;
        final Field groups;
        final Field albums;
        final Field format;
        final Field listener;
        final Constructor<?> photoConstructor;
        final Method setImagePath, setImageUri, setModified, setSize, setTime, setPosition;
        final Method setCounts, getCounts;
        final Method listenerEmpty, listenerError;
        final Method languageChinese;

        private Contract(Method load, Method aggregate, Field groups, Field albums, Field format,
                Field listener, Constructor<?> photoConstructor, Method setImagePath,
                Method setImageUri, Method setModified, Method setSize, Method setTime,
                Method setPosition, Method setCounts, Method getCounts,
                Method listenerEmpty, Method listenerError, Method languageChinese) {
            this.load = load; this.aggregate = aggregate; this.groups = groups;
            this.albums = albums; this.format = format; this.listener = listener;
            this.photoConstructor = photoConstructor; this.setImagePath = setImagePath;
            this.setImageUri = setImageUri; this.setModified = setModified;
            this.setSize = setSize; this.setTime = setTime; this.setPosition = setPosition;
            this.setCounts = setCounts; this.getCounts = getCounts;
            this.listenerEmpty = listenerEmpty; this.listenerError = listenerError;
            this.languageChinese = languageChinese;
        }

        static Contract resolve(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> loaderClass = loader.loadClass(LOADER);
            Class<?> photoClass = loader.loadClass(PHOTO);
            Class<?> argsClass = loader.loadClass(PICK_ARGS);
            method(argsClass, "isSupportCamera", boolean.class);
            Method languageChinese = method(
                    loader.loadClass("com.hannto.foundation.utils.LanguageUtils"), "c", boolean.class);
            Method load = loaderClass.getDeclaredMethod("g", Context.class);
            Method aggregate = loaderClass.getDeclaredMethod("k");
            if (load.getReturnType() != void.class || aggregate.getReturnType() != void.class) {
                throw new NoSuchMethodException("loader method return type");
            }
            load.setAccessible(true);
            aggregate.setAccessible(true);
            Field groups = field(loaderClass, "a", HashMap.class);
            Field albums = field(loaderClass, "b", List.class);
            Field format = field(loaderClass, "c", SimpleDateFormat.class);
            field(loaderClass, "e", argsClass);
            // Verify f by its exact nested interface name and callback descriptors.
            Class<?> listenerType = null;
            for (Class<?> nested : loaderClass.getDeclaredClasses()) {
                if ("com.hannto.photopick.PhotoPickLoader$OnLoadListener".equals(nested.getName())) {
                    listenerType = nested;
                }
            }
            if (listenerType == null) throw new NoSuchFieldException("OnLoadListener");
            Field listener = field(loaderClass, "f", listenerType);
            Method empty = listenerType.getMethod("a");
            Method error = listenerType.getMethod("onError", String.class);
            if (empty.getReturnType() != void.class || error.getReturnType() != void.class) {
                throw new NoSuchMethodException("listener callbacks");
            }
            Constructor<?> constructor = photoClass.getConstructor(boolean.class, String.class);
            Method setPath = method(photoClass, "setImagePath", void.class, String.class);
            Method setUri = method(photoClass, "setImageUri", void.class, Uri.class);
            Method setModified = method(photoClass, "setmLastModifyTimeStampt", void.class, long.class);
            Method setSize = method(photoClass, "setSize", void.class, int.class);
            Method setTime = method(photoClass, "setTime", void.class, String.class);
            Method setPosition = method(photoClass, "setPosition", void.class, int.class);
            Method setCounts = method(photoClass, "setCounts", void.class, int.class);
            Method getCounts = method(photoClass, "getCounts", int.class);
            photoClass.getConstructor(boolean.class);
            return new Contract(load, aggregate, groups, albums, format, listener, constructor,
                    setPath, setUri, setModified, setSize, setTime, setPosition, setCounts,
                    getCounts, empty, error, languageChinese);
        }

        private static Field field(Class<?> owner, String name, Class<?> type)
                throws NoSuchFieldException {
            Field field = owner.getDeclaredField(name);
            if (!type.isAssignableFrom(field.getType()) && field.getType() != type) {
                throw new NoSuchFieldException(name + " type mismatch");
            }
            field.setAccessible(true);
            return field;
        }

        private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... args)
                throws ReflectiveOperationException {
            Method method = owner.getMethod(name, args);
            if (method.getReturnType() != result) throw new NoSuchMethodException(name + " return type");
            return method;
        }
    }

}
