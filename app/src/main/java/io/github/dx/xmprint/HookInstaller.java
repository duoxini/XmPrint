package io.github.dx.xmprint;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.view.View;
import android.widget.RadioGroup;
import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedInterface.HookHandle;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class HookInstaller {
    private final XposedModule module;
    private final RuntimeState state;
    private final List<HookHandle> handles = new ArrayList<>();

    HookInstaller(XposedModule module) {
        this.module = module;
        state = new RuntimeState(module);
    }

    void install(ClassLoader loader) {
        state.info("module", "loaded module=" + BuildConfig.VERSION_NAME + " framework=" + module.getFrameworkName()
                + " version=" + module.getFrameworkVersion() + " api=" + module.getApiVersion());
        installOrientation();
        PhotoLoadOptimizer.install(module, state, loader);
        installTaskForwarding(loader);
        installCleanHome(loader);
        installNavigation(loader);
        installUserCenter(loader);
    }

    private void installOrientation() {
        state.guard("orientation-install", () -> {
            try {
                Method create = Instrumentation.class.getDeclaredMethod(
                        "callActivityOnCreate", Activity.class, Bundle.class);
                handles.add(module.hook(create).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Activity activity = (Activity) chain.getArg(0);
                    state.guard("orientation-create", () -> {
                        if ("com.hannto.functioncore.activity.FunctionActivity"
                                .equals(activity.getClass().getName())
                                && HomeTaskNavigator.bind(activity)) {
                            state.info("home-task-bind", "activity="
                                    + Integer.toHexString(System.identityHashCode(activity)));
                        }
                        if (TargetProfile.followsRotation(activity)) {
                            if (activity.getRequestedOrientation() != ActivityInfo.SCREEN_ORIENTATION_USER) {
                                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER);
                            }
                            state.once("rotation:" + activity.getClass().getName(),
                                    "follow-user activity=" + activity.getClass().getName());
                        }
                    });
                    Object result = chain.proceed();
                    cleanMain(activity);
                    return result;
                }));
                Method orientation = Activity.class.getDeclaredMethod("setRequestedOrientation", int.class);
                handles.add(module.hook(orientation).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Activity activity = (Activity) chain.getThisObject();
                    if (TargetProfile.followsRotation(activity)) {
                        return chain.proceed(new Object[] {ActivityInfo.SCREEN_ORIENTATION_USER});
                    }
                    return chain.proceed();
                }));
                Method resume = Instrumentation.class.getDeclaredMethod("callActivityOnResume", Activity.class);
                handles.add(module.hook(resume).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    Activity activity = (Activity) chain.getArg(0);
                    cleanMain(activity);
                    // Retry after attachment even when the host moves its fragment callbacks.
                    if (TargetProfile.MAIN.equals(activity.getClass().getName())) {
                        activity.getWindow().getDecorView().post(() -> state.guard("home-resume", () -> {
                            if (!activity.isFinishing() && !activity.isDestroyed()) {
                                state.info("home-resume", "task-dashboard=" + applyTaskHome(activity));
                            }
                        }));
                    }
                    return result;
                }));
                state.info("orientation-install", "success");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        });
    }

    private void installCleanHome(ClassLoader loader) {
        state.guard("home-install", () -> {
            try {
                Class<?> home = loader.loadClass("com.mi.print.fragment.DeviceHomePageFragment");
                Method created = home.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
                handles.add(module.hook(created).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    View root = (View) chain.getArg(0);
                    state.guard("home-ui", () -> {
                        state.info("home-ui", "onViewCreated task-dashboard="
                                + applyTaskHome(root));
                    });
                    return result;
                }));
                Method getView = home.getMethod("getView");
                Method hidden = home.getDeclaredMethod("onHiddenChanged", boolean.class);
                handles.add(module.hook(hidden).setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            if (!((Boolean) chain.getArg(0))) {
                                state.guard("home-visible", () -> {
                                try {
                                    View root = (View) getView.invoke(chain.getThisObject());
                                    if (root != null) {
                                        state.info("home-visible", "task-dashboard="
                                                + applyTaskHome(root));
                                    }
                                } catch (ReflectiveOperationException e) {
                                    throw new IllegalStateException(e);
                                }
                                });
                            }
                            return result;
                        }));
                state.info("home-install", "success");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        });
        state.guard("course-install", () -> {
            try {
                Class<?> learn = loader.loadClass("com.hannto.learn.web.HanntoLearnWeb");
                Field web = null;
                for (Field field : learn.getDeclaredFields()) {
                    if (field.getType() != android.webkit.WebView.class
                            || Modifier.isStatic(field.getModifiers())) continue;
                    if (web != null) throw new NoSuchFieldException("ambiguous WebView");
                    web = field;
                }
                if (web == null) throw new NoSuchFieldException("course WebView");
                final Field courseView = web;
                courseView.setAccessible(true);
                Method load = null;
                for (Method candidate : learn.getDeclaredMethods()) {
                    int flags = candidate.getModifiers();
                    if (!Modifier.isPublic(flags) || Modifier.isStatic(flags)
                            || candidate.isSynthetic() || candidate.getReturnType() != void.class
                            || candidate.getParameterCount() != 1 || candidate.getParameterTypes()[0] != boolean.class) continue;
                    if (load != null) throw new NoSuchMethodException("ambiguous course loader");
                    load = candidate;
                }
                if (load == null) throw new NoSuchMethodException("course loader");
                handles.add(module.hook(load).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    View view = (View) courseView.get(chain.getThisObject());
                    if (view != null && view.getId() != 0 && view.getId() == view.getResources()
                            .getIdentifier("web_view", "id", TargetProfile.PACKAGE)
                            && TargetProfile.hasHomeResources(view.getResources())) {
                        state.once("course-load", "blocked homepage/resource course loader");
                        return null;
                    }
                    return chain.proceed();
                }));
                state.info("course-install", "success");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        });
    }

    private void installTaskForwarding(ClassLoader loader) {
        for (String fragmentName : new String[] {
                "com.hannto.functioncore.fragment.DocumentFragment",
                "com.hannto.functioncore.fragment.PhotoFragment",
                "com.hannto.functioncore.fragment.PictureFragment",
                "com.hannto.functioncore.fragment.ScanFragment"}) {
            state.guard("task-forward-install:" + fragmentName, () -> {
                try {
                    Class<?> fragment = loader.loadClass(fragmentName);
                    Method created = fragment.getDeclaredMethod(
                            "onViewCreated", View.class, Bundle.class);
                    handles.add(module.hook(created).setExceptionMode(ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                View root = (View) chain.getArg(0);
                                state.guard("task-forward", () ->
                                        HomeTaskNavigator.dispatch(fragmentName, root,
                                                (marker, forwarded) -> state.info(
                                                        "home-task-" + marker,
                                                        "forwarded=" + forwarded)));
                                return result;
                            }));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    private View.OnClickListener deepLink(String marker, String parentHomeId,
            String fragmentClass, String targetIdName) {
        String functionType;
        if ("function_doc_print".equals(parentHomeId)) {
            functionType = "DOCUMENT";
        } else if ("function_image_print".equals(parentHomeId)) {
            functionType = "PHOTO";
        } else if ("function_shoot".equals(parentHomeId)) {
            functionType = "CAMERA_SCAN";
        } else if ("function_scan".equals(parentHomeId)) {
            functionType = "DEVICE_SCAN";
        } else {
            throw new IllegalArgumentException("unknown parent home action");
        }
        return view -> state.guard("home-task-" + marker, () -> state.info(
                "home-task-" + marker, "parent-forwarded="
                        + HomeTaskNavigator.start(
                                view, parentHomeId, functionType,
                                fragmentClass, targetIdName)));
    }

    private View.OnClickListener parentLink(String marker, String parentHomeId) {
        return view -> state.guard("home-task-" + marker, () -> state.info(
                "home-task-" + marker, "parent-forwarded="
                        + HomeTaskNavigator.openParent(view, parentHomeId)));
    }

    private View.OnClickListener activityLink(String marker, String targetIdName) {
        return view -> state.guard("home-task-" + marker, () -> state.info(
                "home-task-" + marker, "forwarded="
                        + UiCleaner.performActivityViewClick(view, targetIdName)));
    }

    private boolean applyTaskHome(View root) {
        Map<String, View.OnClickListener> actions = new LinkedHashMap<>();
        actions.put("doc-photo", deepLink("doc-photo", "function_doc_print",
                "com.hannto.functioncore.fragment.DocumentFragment", "ll_photo_document"));
        actions.put("doc-local", deepLink("doc-local", "function_doc_print",
                "com.hannto.functioncore.fragment.DocumentFragment", "ll_local_document"));
        actions.put("doc-mine", deepLink("doc-mine", "function_doc_print",
                "com.hannto.functioncore.fragment.DocumentFragment", "ll_scanned"));
        actions.put("photo-album", deepLink("photo-album", "function_image_print",
                "com.hannto.functioncore.fragment.PhotoFragment", "local_album_layout"));
        actions.put("photo-puzzle", deepLink("photo-puzzle", "function_image_print",
                "com.hannto.functioncore.fragment.PhotoFragment", "puzzle_layout"));
        actions.put("photo-id", parentLink("photo-id", "function_image_print"));
        actions.put("camera-doc", deepLink("camera-doc", "function_shoot",
                "com.hannto.functioncore.fragment.PictureFragment", "document_picture_layout"));
        actions.put("camera-word", deepLink("camera-word", "function_shoot",
                "com.hannto.functioncore.fragment.PictureFragment", "img2word_layout"));
        actions.put("camera-excel", deepLink("camera-excel", "function_shoot",
                "com.hannto.functioncore.fragment.PictureFragment", "img2excel_layout"));
        actions.put("camera-id", deepLink("camera-id", "function_shoot",
                "com.hannto.functioncore.fragment.PictureFragment", "idcard_layout"));
        actions.put("scan-doc", deepLink("scan-doc", "function_scan",
                "com.hannto.functioncore.fragment.ScanFragment", "document_scan_layout"));
        actions.put("scan-id", parentLink("scan-id", "function_scan"));
        actions.put("my-device", activityLink("my-device", "ll_user_my_device"));
        boolean arranged = UiCleaner.arrangeTaskHome(root, actions);
        boolean cleaned = arranged && UiCleaner.cleanHome(root);
        state.info("home-clean", "course-container-hidden=" + cleaned);
        return arranged;
    }

    private boolean applyTaskHome(Activity activity) {
        int headerId = activity.getResources().getIdentifier(
                "homepage_header_bar_layout", "id", TargetProfile.PACKAGE);
        View header = headerId == 0 ? null : activity.findViewById(headerId);
        if (header == null || !(header.getParent() instanceof View)) {
            return false;
        }
        return applyTaskHome((View) header.getParent());
    }

    private void installNavigation(ClassLoader loader) {
        state.guard("navigation-install", () -> {
            try {
                Class<?> main = loader.loadClass(TargetProfile.MAIN);
                Method selected = main.getDeclaredMethod(
                        "onCheckedChanged", RadioGroup.class, int.class);
                handles.add(module.hook(selected).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    boolean[] redirected = {false};
                    RadioGroup group = (RadioGroup) chain.getArg(0);
                    state.guard("navigation-restore", () -> {
                        int study = group.getResources().getIdentifier("rb_main_study", "id", TargetProfile.PACKAGE);
                        int home = group.getResources().getIdentifier("rb_main_home", "id", TargetProfile.PACKAGE);
                        if (study != 0 && home != 0 && ((Integer) chain.getArg(1)) == study
                                && group.findViewById(home) != null) {
                            group.check(home);
                            redirected[0] = true;
                        }
                    });
                    Object result = redirected[0] ? null : chain.proceed();
                    int home = group.getResources().getIdentifier(
                            "rb_main_home", "id", TargetProfile.PACKAGE);
                    if (!redirected[0] && ((Integer) chain.getArg(1)) == home) {
                        group.post(() -> state.guard("home-selected", () -> {
                            Activity activity = UiCleaner.findActivity(group.getContext());
                            if (activity != null) {
                                state.info("home-selected", "task-dashboard="
                                        + applyTaskHome(activity));
                            }
                        }));
                    }
                    return result;
                }));
                state.info("navigation-install", "success");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        });
    }

    private void cleanMain(Activity activity) {
        if (!TargetProfile.MAIN.equals(activity.getClass().getName())) return;
        state.guard("navigation-ui", () -> state.once("navigation-ui",
                "resource-tab-hidden=" + UiCleaner.cleanMain(activity)));
    }

    private void installUserCenter(ClassLoader loader) {
        state.guard("user-center-install", () -> {
            try {
                Class<?> user = loader.loadClass("com.hannto.usercenter.fragment.UserCenterFragment");
                Method created = user.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
                handles.add(module.hook(created).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    View root = (View) chain.getArg(0);
                    state.guard("user-center-ui", () ->
                            state.once("user-center-ui", "membership-and-rating-hidden="
                                    + UiCleaner.cleanUserCenter(root)));
                    return result;
                }));
                Method getView = user.getMethod("getView");
                Method resume = user.getDeclaredMethod("onResume");
                handles.add(module.hook(resume).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    state.guard("user-center-resume", () -> {
                        try { UiCleaner.cleanUserCenter((View) getView.invoke(chain.getThisObject())); }
                        catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
                    });
                    return result;
                }));
                state.info("user-center-install", "success");
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        });
    }
}
