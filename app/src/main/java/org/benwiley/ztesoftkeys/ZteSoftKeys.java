package org.benwiley.ztesoftkeys;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Optional bridge to the ZTE soft-key framework found on some ZTE Android phones.
 *
 * Reflection avoids a compile-time dependency on ZTE framework classes. On devices
 * without the expected ZTE framework API, public operations return false and do
 * nothing.
 *
 * Intended lifecycle:
 *   onResume: initialize(context), then set(...) or restoreDefault(...)
 *   while active: set(...) and restoreDefault(...) may replace one another
 *   onPause: deinitialize()
 *
 * Initialization is explicit. On a supported device, set(), restoreDefault(), and
 * deinitialize() throw IllegalStateException if initialize() has not succeeded.
 */
public final class ZteSoftKeys {
    private static final String TAG = "ZteSoftKeys";
    private static final String MANAGER_CLASS = "android.app.softkey.SoftKeyManager";
    private static final String TYPE_CLASS = "android.app.softkey.SoftKeyType";

    /** Configuration ID used by the supplied ZTE VideoPlayer.apk. */
    public static final int DEFAULT_CONFIG_ID = 1;

    private static final Object LOCK = new Object();
    private static final Map<Integer, RegisteredConfig> REGISTERED = new HashMap<>();

    private static volatile Api cachedApi;
    private static volatile boolean apiLookupDone;
    private static boolean initialized;

    /** True only after this helper successfully called defaultSet(). */
    private static boolean defaultControlActive;

    private ZteSoftKeys() { }

    /** Description of one soft-key slot. A null Key leaves that slot unspecified. */
    public static final class Key {
        public final int keyCode;
        public final String label;
        /** Drawable-based icon, for the existing Drawable constructor path. */
        public final Drawable icon;
        /** Application drawable resource ID, for ZTE's SoftKeyType(int, String, int) constructor. */
        public final int iconResourceId;

        public Key(int keyCode, String label) {
            this(keyCode, label, (Drawable) null);
        }

        /** Existing API: supply an actual Drawable. */
        public Key(int keyCode, String label, Drawable icon) {
            this.keyCode = keyCode;
            this.label = label;
            this.icon = icon;
            this.iconResourceId = 0;
        }

        /** ZTE Launcher-style API: supply this application's R.drawable resource ID. */
        public Key(int keyCode, String label, int iconResourceId) {
            this.keyCode = keyCode;
            this.label = label;
            this.icon = null;
            this.iconResourceId = iconResourceId;
        }
    }

    /** True if the ZTE framework classes and expected methods are available. */
    public static boolean isSupported() {
        return getApi() != null;
    }

    /** Initialize the ZTE manager once for the current foreground/activity session. */
    public static boolean initialize(Context context) {
        if (context == null) return false;
        Api api = getApi();
        if (api == null) return false;

        synchronized (LOCK) {
            return initializeLocked(context, api);
        }
    }

    /**
     * Install or replace the helper's default custom configuration.
     * If defaultSet() was previously activated through this helper, it is released
     * before quickSet() is called.
     */
    public static boolean set(Context context, Key left, Key center, Key right) {
        return set(context, DEFAULT_CONFIG_ID, left, center, right);
    }

    /**
     * Install or replace a custom configuration under configId. This helper tracks
     * each configId independently; applications using one configuration per
     * Activity should use DEFAULT_CONFIG_ID consistently.
     */
    public static boolean set(Context context, int configId,
                              Key left, Key center, Key right) {
        if (context == null) return false;
        Api api = getApi();
        if (api == null) return false;

        synchronized (LOCK) {
            requireInitializedLocked("set");

            // Switching from default mode to custom mode: release default control
            // before registering custom keys.
            if (!releaseDefaultControlLocked(api)) return false;

            RegisteredConfig previous = REGISTERED.get(configId);
            if (previous != null) {
                try {
                    api.quickUnSet.invoke(null, configId,
                            previous.left, previous.center, previous.right);
                    REGISTERED.remove(configId);
                } catch (Exception e) {
                    logFailure("Could not remove previous custom soft-key configuration", e);
                    return false;
                } catch (LinkageError e) {
                    logFailure("ZTE linkage failed while replacing custom soft keys", e);
                    return false;
                }
            }

            try {
                Object leftObject = makeSoftKey(api, left);
                Object centerObject = makeSoftKey(api, center);
                Object rightObject = makeSoftKey(api, right);

                api.quickSet.invoke(null, configId,
                        leftObject, centerObject, rightObject);

                REGISTERED.put(configId,
                        new RegisteredConfig(leftObject, centerObject, rightObject));
                return true;
            } catch (Exception e) {
                logFailure("Could not set custom soft keys", e);
                return false;
            } catch (LinkageError e) {
                logFailure("ZTE linkage failed while setting custom soft keys", e);
                return false;
            }
        }
    }

    /**
     * Switch to the framework's default soft-key control.
     * All custom registrations tracked by this helper are removed first. If any
     * custom removal fails, defaultSet() is not called, avoiding two active modes.
     */
    public static boolean restoreDefault(Context context) {
        if (context == null) return false;
        Api api = getApi();
        if (api == null) return false;

        synchronized (LOCK) {
            requireInitializedLocked("restoreDefault");

            if (!removeAllCustomConfigsLocked(api)) return false;

            // Make repeated restoreDefault() calls a clean release/re-apply cycle.
            if (!releaseDefaultControlLocked(api)) return false;

            try {
                api.defaultSet.invoke(null);
                defaultControlActive = true;
                return true;
            } catch (Exception e) {
                logFailure("Could not restore the ZTE default soft keys", e);
                return false;
            } catch (LinkageError e) {
                logFailure("ZTE linkage failed while restoring default soft keys", e);
                return false;
            }
        }
    }

    /**
     * End this manager session. Tracked custom configurations and an active default
     * control are released before deInitSoftKey().
     */
    public static boolean deinitialize() {
        Api api = getApi();
        if (api == null) return false;

        synchronized (LOCK) {
            requireInitializedLocked("deinitialize");

            boolean cleanupSucceeded = removeAllCustomConfigsLocked(api);
            if (!releaseDefaultControlLocked(api)) {
                cleanupSucceeded = false;
            }

            try {
                api.deInitSoftKey.invoke(null);
                initialized = false;
                REGISTERED.clear();
                defaultControlActive = false;
                return cleanupSucceeded;
            } catch (Exception e) {
                logFailure("Could not deinitialize the ZTE soft-key manager", e);
                return false;
            } catch (LinkageError e) {
                logFailure("ZTE linkage failed during soft-key deinitialization", e);
                return false;
            }
        }
    }

    private static boolean initializeLocked(Context context, Api api) {
        if (initialized) return true;
        try {
            api.initSoftKey.invoke(null, context);
            initialized = true;
            return true;
        } catch (Exception e) {
            logFailure("Could not initialize the ZTE soft-key manager", e);
            return false;
        } catch (LinkageError e) {
            logFailure("ZTE linkage failed during soft-key initialization", e);
            return false;
        }
    }

    private static void requireInitializedLocked(String operation) {
        if (!initialized) {
            throw new IllegalStateException(
                    "ZteSoftKeys." + operation + "() called before initialize(context) "
                            + "succeeded");
        }
    }

    /** Returns true if no default control was active or it was successfully released. */
    private static boolean releaseDefaultControlLocked(Api api) {
        if (!defaultControlActive) return true;
        try {
            api.defaultControlUnSet.invoke(null);
            defaultControlActive = false;
            return true;
        } catch (Exception e) {
            logFailure("Could not release ZTE default soft-key control", e);
            return false;
        } catch (LinkageError e) {
            logFailure("ZTE linkage failed while releasing default soft-key control", e);
            return false;
        }
    }

    /** Attempts to remove every custom registration, retaining entries that fail. */
    private static boolean removeAllCustomConfigsLocked(Api api) {
        boolean succeeded = true;
        Iterator<Map.Entry<Integer, RegisteredConfig>> iterator =
                REGISTERED.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<Integer, RegisteredConfig> entry = iterator.next();
            RegisteredConfig config = entry.getValue();
            try {
                api.quickUnSet.invoke(null, entry.getKey(),
                        config.left, config.center, config.right);
                iterator.remove();
            } catch (Exception e) {
                succeeded = false;
                logFailure("Could not remove custom soft-key configuration "
                        + entry.getKey(), e);
            } catch (LinkageError e) {
                succeeded = false;
                logFailure("ZTE linkage failed while removing custom soft-key configuration "
                        + entry.getKey(), e);
            }
        }
        return succeeded;
    }

    private static Object makeSoftKey(Api api, Key key) throws Exception {
        if (key == null) return null;

        if (key.iconResourceId != 0) {
            if (api.softKeyResourceConstructor == null) {
                throw new NoSuchMethodException(
                        "ZTE SoftKeyType(int, String, int) constructor is unavailable");
            }
            return api.softKeyResourceConstructor.newInstance(
                    key.keyCode, key.label, key.iconResourceId);
        }

        return api.softKeyDrawableConstructor.newInstance(
                key.keyCode, key.label, key.icon);
    }

    private static Api getApi() {
        if (apiLookupDone) return cachedApi;

        synchronized (LOCK) {
            if (apiLookupDone) return cachedApi;
            if (!isZteBuild()) {
                apiLookupDone = true;
                cachedApi = null;
                return null;
            }

            try {
                ClassLoader loader = ZteSoftKeys.class.getClassLoader();
                Class<?> managerClass = Class.forName(MANAGER_CLASS, false, loader);
                Class<?> softKeyTypeClass = Class.forName(TYPE_CLASS, false, loader);

                Constructor<?> softKeyDrawableConstructor = softKeyTypeClass.getConstructor(
                        int.class, String.class, Drawable.class);
                Constructor<?> softKeyResourceConstructor = null;
                try {
                    softKeyResourceConstructor = softKeyTypeClass.getConstructor(
                            int.class, String.class, int.class);
                } catch (NoSuchMethodException e) {
                    // Keep the existing Drawable API usable on ZTE builds without this overload.
                    logFailure("ZTE SoftKeyType resource-ID constructor is unavailable", e);
                }
                Method initSoftKey = managerClass.getMethod("initSoftKey", Context.class);
                Method quickSet = managerClass.getMethod("quickSet", int.class,
                        softKeyTypeClass, softKeyTypeClass, softKeyTypeClass);
                Method quickUnSet = managerClass.getMethod("quickUnSet", int.class,
                        softKeyTypeClass, softKeyTypeClass, softKeyTypeClass);
                Method defaultSet = managerClass.getMethod("defaultSet");
                Method defaultControlUnSet = managerClass.getMethod("defaultControlUnSet");
                Method deInitSoftKey = managerClass.getMethod("deInitSoftKey");

                cachedApi = new Api(softKeyDrawableConstructor, softKeyResourceConstructor,
                        initSoftKey, quickSet, quickUnSet, defaultSet,
                        defaultControlUnSet, deInitSoftKey);
            } catch (Exception e) {
                logFailure("ZTE soft-key API not available", e);
                cachedApi = null;
            } catch (LinkageError e) {
                logFailure("Could not load ZTE soft-key framework classes", e);
                cachedApi = null;
            }

            apiLookupDone = true;
            return cachedApi;
        }
    }

    private static boolean isZteBuild() {
        return containsZte(Build.MANUFACTURER) || containsZte(Build.BRAND);
    }

    private static boolean containsZte(String value) {
        return value != null && value.toLowerCase(Locale.US).contains("zte");
    }

    private static void logFailure(String message, Throwable error) {
        Log.w(TAG, message, error);
    }

    private static final class RegisteredConfig {
        final Object left;
        final Object center;
        final Object right;

        RegisteredConfig(Object left, Object center, Object right) {
            this.left = left;
            this.center = center;
            this.right = right;
        }
    }

    private static final class Api {
        final Constructor<?> softKeyDrawableConstructor;
        final Constructor<?> softKeyResourceConstructor;
        final Method initSoftKey;
        final Method quickSet;
        final Method quickUnSet;
        final Method defaultSet;
        final Method defaultControlUnSet;
        final Method deInitSoftKey;

        Api(Constructor<?> softKeyDrawableConstructor,
            Constructor<?> softKeyResourceConstructor, Method initSoftKey,
            Method quickSet, Method quickUnSet, Method defaultSet,
            Method defaultControlUnSet, Method deInitSoftKey) {
            this.softKeyDrawableConstructor = softKeyDrawableConstructor;
            this.softKeyResourceConstructor = softKeyResourceConstructor;
            this.initSoftKey = initSoftKey;
            this.quickSet = quickSet;
            this.quickUnSet = quickUnSet;
            this.defaultSet = defaultSet;
            this.defaultControlUnSet = defaultControlUnSet;
            this.deInitSoftKey = deInitSoftKey;
        }
    }
}
