package com.naua_morphix_launcher.app.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import com.naua_morphix_launcher.app.model.AppItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

import android.util.LruCache
import android.graphics.drawable.Drawable
import android.app.ActivityOptions
import android.graphics.Rect
import android.view.View

object AppLoader {
    /**
     * Кэш иконок по размеру в байтах, а не по количеству.
     * Иконки — растеризованные Drawable, на xxxhdpi это ~0.5 МБ каждая,
     * поэтому 150 штук держали бы ~86 МБ и никогда бы не вытеснялись.
     */
    private const val ICON_CACHE_BYTES = 24 * 1024 * 1024

    private val iconCache = object : LruCache<String, Drawable>(ICON_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Drawable): Int = approxDrawableBytes(value)
    }

    private val labelCache = LruCache<String, String>(256)

    /** Вызывается из MorphixApp.onTrimMemory — освобождает кэш при нехватке памяти. */
    fun onTrimMemory(trimLevel: Int) {
        if (trimLevel >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            iconCache.evictAll()
            labelCache.evictAll()
        }
    }

    /** Сбрасывает кэш конкретного пакета (обновление/удаление приложения). */
    fun invalidatePackage(packageName: String) {
        val prefix = "$packageName#"
        iconCache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { iconCache.remove(it) }
        labelCache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { labelCache.remove(it) }
    }

    /** Грубая оценка размера Drawable в байтах, чтобы не удерживать десятки мегабайт иконок. */
    private fun approxDrawableBytes(d: Drawable): Int {
        if (d is android.graphics.drawable.BitmapDrawable) {
            return d.bitmap?.allocationByteCount ?: 1024
        }
        val w = (if (d.intrinsicWidth > 0) d.intrinsicWidth else 96).coerceIn(1, 1024)
        val h = (if (d.intrinsicHeight > 0) d.intrinsicHeight else 96).coerceIn(1, 1024)
        return w * h * 4 + 16 // ARGB_8888 + заголовок объекта
    }

    /**
     * Растеризует нормализованную иконку в BitmapDrawable единого размера на фоновом потоке.
     * Это убирает многослойную отрисовку AdaptiveIconDrawable и гарантирует одинаковый
     * intrinsicWidth/Height у всех иконок — ImageView.setImageDrawable() больше не вызывает requestLayout() при скролле.
     */
    private fun rasterizeIcon(context: Context, drawable: Drawable): Drawable {
        val sizePx = (72 * context.resources.displayMetrics.density).toInt().coerceIn(128, 216)
        return try {
            val bmp = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            drawable.setBounds(0, 0, sizePx, sizePx)
            drawable.draw(canvas)
            android.graphics.drawable.BitmapDrawable(context.resources, bmp)
        } catch (e: Exception) {
            drawable
        }
    }

    /**
     * Загрузка ВСЕХ приложений: Основное пространство + Второе пространство (Dual Apps / Work Profile)
     */
    suspend fun loadApps(context: Context): List<AppItem> = withContext(Dispatchers.IO) {
        val appList = mutableListOf<AppItem>()
        val packageManager = context.packageManager
        val myUser = Process.myUserHandle()
        val seenSignatures = mutableSetOf<String>()

        // 1. Сканирование через LauncherApps для всех пользовательских профилей (Второе пространство / Клоны)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            if (launcherApps != null) {
                val profiles = launcherApps.profiles
                for (profile in profiles) {
                    val isSecondSpace = (profile != myUser)
                    try {
                        val activities = launcherApps.getActivityList(null, profile)
                        for (activity in activities) {
                            val pkg = activity.applicationInfo.packageName
                            if (pkg == context.packageName) continue

                            val sig = "$pkg#$profile"
                            if (seenSignatures.contains(sig)) continue
                            seenSignatures.add(sig)

                            // getLabel/getBadgedIcon — кросс-процессные вызовы в system_server,
                            // поэтому результат кэшируем, иначе повторная загрузка стоит секунды
                            var label = labelCache.get(sig)
                            var icon = iconCache.get(sig)
                            if (label == null || icon == null) {
                                if (label == null) {
                                    label = activity.label?.toString() ?: pkg
                                    labelCache.put(sig, label)
                                }
                                if (icon == null) {
                                    icon = activity.getBadgedIcon(context.resources.configuration.densityDpi)
                                    // Легаси-иконки на тарелку Gwen: иначе они «врастают»
                                    // в края сквиркла и выглядят крупнее адаптивных соседей.
                                    if (icon != null) {
                                        icon = rasterizeIcon(context, IconNormalizer.normalize(icon))
                                        iconCache.put(sig, icon)
                                    }
                                }
                            }

                            appList.add(
                                AppItem(
                                    label = label,
                                    packageName = pkg,
                                    activityName = activity.name,
                                    icon = icon,
                                    userHandle = profile,
                                    isSecondSpace = isSecondSpace
                                )
                            )
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
        }

        // 2. Дополнительное сканирование через PackageManager только если LauncherApps не вернул приложений (fallback)
        if (appList.isEmpty()) {
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PackageManager.MATCH_ALL
            } else {
                0
            }

            try {
                val resolveInfos = packageManager.queryIntentActivities(mainIntent, flags)
            for (info in resolveInfos) {
                // activityInfo — nullable-поле ResolveInfo: без проверки один битый
                // элемент ронял весь цикл и терялись все приложения после него
                val activityInfo = info.activityInfo ?: continue
                val pkgName = activityInfo.packageName
                if (pkgName == context.packageName) continue

                val sig = "$pkgName#$myUser"
                if (seenSignatures.contains(sig)) continue
                seenSignatures.add(sig)

                val label = try {
                    info.loadLabel(packageManager)?.toString() ?: pkgName
                } catch (e: Exception) {
                    pkgName
                }

                var icon = iconCache.get(sig)
                if (icon == null) {
                    icon = try {
                        info.loadIcon(packageManager)
                    } catch (e: Exception) {
                        null
                    }
                    if (icon != null) {
                        // Та же нормализация оптического размера, что выше:
                        // фолбэк-ветка иначе показывала legacy-иконки «огромными».
                        icon = rasterizeIcon(context, IconNormalizer.normalize(icon))
                        iconCache.put(sig, icon)
                    }
                }

                appList.add(
                    AppItem(
                        label = label,
                        packageName = pkgName,
                        activityName = activityInfo.name,
                        icon = icon,
                        userHandle = myUser,
                        isSecondSpace = false
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

        // Сортировка по алфавиту
        val collator = Collator.getInstance(Locale.getDefault())
        appList.sortWith { a, b -> collator.compare(a.label, b.label) }

        appList
    }

    /**
     * Надежный запуск приложения в правильном пространстве (UserHandle) с аппаратной анимацией раскрытия
     */
    fun launchApp(context: Context, item: AppItem, sourceView: View? = null, smoothAnimations: Boolean = true): Boolean {
        return try {
            val animOptions = if (smoothAnimations && sourceView != null && sourceView.width > 0 && sourceView.height > 0) {
                ActivityOptions.makeClipRevealAnimation(sourceView, 0, 0, sourceView.width, sourceView.height).toBundle()
            } else null

            // Если приложение запущено во Втором пространстве или имеет свой UserHandle
            if (item.userHandle != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                if (launcherApps != null) {
                    val bounds = if (smoothAnimations && sourceView != null && sourceView.width > 0 && sourceView.height > 0) {
                        val loc = IntArray(2)
                        sourceView.getLocationOnScreen(loc)
                        Rect(loc[0], loc[1], loc[0] + sourceView.width, loc[1] + sourceView.height)
                    } else null
                    launcherApps.startMainActivity(
                        ComponentName(item.packageName, item.activityName),
                        item.userHandle,
                        bounds,
                        animOptions
                    )
                    return true
                }
            }

            val launchIntent = context.packageManager.getLaunchIntentForPackage(item.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(launchIntent, animOptions)
                return true
            }

            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(item.packageName, item.activityName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }
            context.startActivity(intent, animOptions)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
