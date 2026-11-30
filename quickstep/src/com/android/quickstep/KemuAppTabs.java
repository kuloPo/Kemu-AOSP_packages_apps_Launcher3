package com.android.quickstep;

import android.animation.ValueAnimator;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.TaskInfo;
import android.app.WindowConfiguration;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.window.WindowContainerTransaction;
import android.window.WindowOrganizer;

import com.android.launcher3.AbstractFloatingView;
import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;
import com.android.launcher3.anim.AnimatorListeners;
import com.android.launcher3.util.Executors;
import com.android.launcher3.util.KemuTabLaunch;
import com.android.quickstep.views.RecentsView;
import com.android.systemui.shared.recents.model.Task;
import com.android.systemui.shared.recents.model.ThumbnailData;
import com.android.systemui.shared.system.ActivityManagerWrapper;

import java.util.function.Consumer;

/** Keeps Quickstep on the desktop and app tasks on their Kemu tab displays. */
public final class KemuAppTabs {
    private KemuAppTabs() { }

    private static boolean isTab(Context context, int displayId) {
        if (displayId <= Display.DEFAULT_DISPLAY) return false;
        Display display = context.getSystemService(DisplayManager.class).getDisplay(displayId);
        return display != null && "com.android.emulator.multidisplay".equals(
                display.getOwnerPackageName());
    }

    public static boolean usesAppTabForRecents(Context context, Task.TaskKey task) {
        if (!KemuTabLaunch.enabled() || context.getDisplayId() != Display.DEFAULT_DISPLAY
                || task.userId != UserHandle.USER_SYSTEM
                || (task.topActivityType != WindowConfiguration.ACTIVITY_TYPE_STANDARD
                    && task.topActivityType != WindowConfiguration.ACTIVITY_TYPE_UNDEFINED)) {
            return false;
        }
        String pkg = task.getPackageName();
        if (pkg == null || pkg.equals(context.getPackageName())) return false;
        if (task.displayId > Display.DEFAULT_DISPLAY) {
            Display display = context.getSystemService(DisplayManager.class).getDisplay(task.displayId);
            if (display != null) {
                return "com.android.emulator.multidisplay".equals(display.getOwnerPackageName());
            }
        }
        return task.baseIntent.hasCategory(Intent.CATEGORY_LAUNCHER)
                || context.getPackageManager().getLaunchIntentForPackage(pkg) != null;
    }

    public enum LaunchResult { STARTED, HANDLED, FAILED }

    public static void startRecentTab(Context context, Task.TaskKey task, ActivityOptions options,
            Consumer<LaunchResult> completed) {
        startRecentTab(context, task, options, false, completed);
    }

    public static void startRecentTab(Context context, Task.TaskKey task, ActivityOptions options,
            boolean animate, Consumer<LaunchResult> completed) {
        Executors.MAIN_EXECUTOR.execute(() -> {
            Launcher launcher = LauncherActivityInterface.INSTANCE.getCreatedContainer();
            RecentsView<?, ?> recents = launcher == null ? null : launcher.getOverviewPanel();
            Runnable open = () -> {
                if (animate && recents != null && recents.getTaskViewByTaskId(task.id) != null
                        && launcher.isInState(LauncherState.OVERVIEW)
                        && ValueAnimator.areAnimatorsEnabled()) {
                    Executors.UI_HELPER_EXECUTOR.execute(() -> {
                        ThumbnailData snapshot = ActivityManagerWrapper.getInstance()
                                .takeTaskThumbnail(task.id);
                        Executors.MAIN_EXECUTOR.execute(() -> animateTabLaunch(
                                launcher, recents, task, snapshot, options, completed));
                    });
                } else {
                    openRecentTab(context, task, options, completed);
                }
            };
            if (recents == null || recents.getRecentsAnimationController() == null) {
                open.run();
                return;
            }
            // Shell restores live task surfaces to their original display when recents finishes.
            recents.switchToScreenshot(() -> recents.finishRecentsAnimation(
                    true /* toHome */, false /* shouldPip */, open));
        });
    }

    private static void animateTabLaunch(Launcher launcher, RecentsView<?, ?> recents,
            Task.TaskKey task, ThumbnailData snapshot, ActivityOptions options,
            Consumer<LaunchResult> completed) {
        if (launcher.isDestroyed() || !launcher.isInState(LauncherState.OVERVIEW)) {
            completed.accept(LaunchResult.HANDLED);
            return;
        }
        int page = recents.indexOfChild(recents.getTaskViewByTaskId(task.id));
        if (page < 0) {
            completed.accept(LaunchResult.FAILED);
            return;
        }
        if (snapshot.getThumbnail() != null) {
            RecentsModel.INSTANCE.get(launcher).onTaskSnapshotChanged(task.id, snapshot);
        }
        // The task opens on another display. Finish the card animation on the desktop first.
        int duration = LauncherState.BACKGROUND_APP.getTransitionDuration(launcher, true);
        recents.snapToPage(page, Math.max(1, Math.round(duration * ValueAnimator.getDurationScale())));
        launcher.getStateManager().goToState(LauncherState.BACKGROUND_APP, true,
                AnimatorListeners.forEndCallback(success -> {
                    if (!success) {
                        completed.accept(LaunchResult.HANDLED);
                        return;
                    }
                    try {
                        var focused = ActivityTaskManager.getService().getFocusedRootTaskInfo();
                        if (focused == null || focused.displayId != Display.DEFAULT_DISPLAY
                                || focused.getActivityType() != WindowConfiguration.ACTIVITY_TYPE_HOME) {
                            launcher.getStateManager().goToState(LauncherState.OVERVIEW, false);
                            completed.accept(LaunchResult.HANDLED);
                            return;
                        }
                    } catch (RemoteException e) {
                        launcher.getStateManager().goToState(LauncherState.OVERVIEW, false);
                        completed.accept(LaunchResult.FAILED);
                        return;
                    }
                    openRecentTab(launcher, task, options, result -> {
                        if (result != LaunchResult.STARTED
                                && launcher.isInState(LauncherState.BACKGROUND_APP)) {
                            launcher.getStateManager().goToState(LauncherState.OVERVIEW, false);
                        }
                        completed.accept(result);
                    });
                }));
    }

    private static void openRecentTab(Context context, Task.TaskKey task, ActivityOptions options,
            Consumer<LaunchResult> completed) {
        Bundle request = new Bundle();
        request.putInt("recentTaskId", task.id);
        KemuTabLaunch.open(context, task.getPackageName(), request, reply -> {
            if (reply != null && reply.getBoolean("handled")) {
                completed.accept(LaunchResult.HANDLED);
                return;
            }
            if (reply == null || !reply.containsKey("display")) {
                completed.accept(LaunchResult.FAILED);
                return;
            }
            options.setLaunchDisplayId(reply.getInt("display"));
            completed.accept(ActivityManagerWrapper.getInstance().startActivityFromRecents(task, options)
                    ? LaunchResult.STARTED : LaunchResult.FAILED);
        });
    }

    public static void onDesktopFocusChanged(Context context) {
        if (!KemuTabLaunch.enabled()) return;
        // TaskStackListener reports focus within each display. The top resumed activity
        // also changes when Android switches between displays with unchanged task stacks.
        Executors.UI_HELPER_EXECUTOR.execute(() -> {
            try {
                context.getContentResolver().call(
                        Uri.parse("content://com.android.emulator.multidisplay.tabs"),
                        "refreshFocus", null, null);
            } catch (RuntimeException e) {
                Log.w("KemuTabs", "Tab provider unavailable", e);
            }
        });
    }

    static boolean showOverviewFromTab(Context context) {
        if (!KemuTabLaunch.enabled()) return false;
        try {
            var service = ActivityTaskManager.getService();
            var focused = service.getFocusedRootTaskInfo();
            if (focused == null || !isTab(context, focused.displayId)) return false;
            Executors.UI_HELPER_EXECUTOR.execute(() -> {
                ThumbnailData snapshot = ActivityManagerWrapper.getInstance()
                        .takeTaskThumbnail(focused.taskId);
                Executors.MAIN_EXECUTOR.execute(() -> showDesktopOverview(context, focused, snapshot));
            });
            return true;
        } catch (RemoteException e) {
            Log.w("KemuTabs", "Cannot focus the overview display", e);
            return false;
        }
    }

    private static void prepareOverview(Launcher launcher, TaskInfo task, ThumbnailData snapshot) {
        AbstractFloatingView.closeAllOpenViews(launcher, false);
        launcher.getStateManager().goToState(LauncherState.BACKGROUND_APP, false);
        RecentsView<?, ?> recents = launcher.getOverviewPanel();
        recents.showAppTabSnapshot(task, snapshot);
    }

    private static void animateOverview(Launcher launcher) {
        if (!launcher.isInState(LauncherState.BACKGROUND_APP)) return;
        RecentsView<?, ?> recents = launcher.getOverviewPanel();
        RecentsView.TASK_THUMBNAIL_SPLASH_ALPHA.setValue(recents, 0f);
        launcher.getStateManager().goToState(LauncherState.OVERVIEW, true);
    }

    private static void animateOnResume(Launcher launcher) {
        launcher.addEventCallback(Launcher.EVENT_RESUMED, () ->
                launcher.getRootView().postOnAnimation(() -> animateOverview(launcher)));
    }

    private static void showDesktopOverview(Context context, TaskInfo task, ThumbnailData snapshot) {
        try {
            var focused = ActivityTaskManager.getService().getFocusedRootTaskInfo();
            if (focused == null || focused.taskId != task.taskId) return;
        } catch (RemoteException e) {
            Log.w("KemuTabs", "Cannot check overview source", e);
            return;
        }
        Launcher launcher = LauncherActivityInterface.INSTANCE.getCreatedContainer();
        if (launcher == null) {
            Launcher.ACTIVITY_TRACKER.registerCallback((created, started) -> {
                prepareOverview(created, task, snapshot);
                animateOnResume(created);
                return false;
            }, "Kemu overview");
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(Display.DEFAULT_DISPLAY);
            Intent home = new Intent(OverviewComponentObserver.INSTANCE.get(context)
                    .getHomeIntent(Display.DEFAULT_DISPLAY));
            context.startActivity(home.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION), options.toBundle());
            return;
        }

        LauncherState previousState = launcher.getStateManager().getState();
        prepareOverview(launcher, task, snapshot);
        View root = launcher.getWindow().getDecorView();
        Runnable focus = new Runnable() {
            private boolean handled;

            @Override public void run() {
                if (handled || launcher.isDestroyed()) return;
                handled = true;
                root.removeCallbacks(this);
                try {
                    var atm = ActivityTaskManager.getService();
                    var current = atm.getFocusedRootTaskInfo();
                    if (current == null || current.taskId != task.taskId) {
                        if (launcher.isInState(LauncherState.BACKGROUND_APP)) {
                            launcher.getStateManager().goToState(previousState, false);
                        }
                        return;
                    }
                    atm.setFocusedTask(launcher.getTaskId());
                    animateOverview(launcher);
                } catch (RemoteException e) {
                    Log.w("KemuTabs", "Cannot focus the overview task", e);
                }
            }
        };
        Runnable afterDraw = () -> {
            RecentsView<?, ?> recents = launcher.getOverviewPanel();
            recents.runOnPageScrollsInitialized(() -> ViewUtils.postFrameDrawn(recents, focus));
            // A window that stops drawing during the handoff can still receive focus.
            root.postDelayed(focus, 300);
        };
        if (launcher.isStarted() && root.getWindowVisibility() == View.VISIBLE) {
            afterDraw.run();
            return;
        }

        try {
            // Uncover Home on display 0 while the user still sees the app tab.
            var home = ActivityTaskManager.getService().getRootTaskInfoOnDisplay(
                    WindowConfiguration.WINDOWING_MODE_UNDEFINED,
                    WindowConfiguration.ACTIVITY_TYPE_HOME, Display.DEFAULT_DISPLAY);
            if (home != null) {
                launcher.addEventCallback(Launcher.EVENT_RESUMED, afterDraw);
                new WindowOrganizer().applyTransaction(
                        new WindowContainerTransaction().reorder(home.token, true));
            } else {
                focus.run();
            }
        } catch (RemoteException e) {
            Log.w("KemuTabs", "Cannot uncover the overview task", e);
            focus.run();
        }
    }

    public static boolean belongsToDesktopOverview(Context context, int taskDisplay) {
        return taskDisplay > Display.DEFAULT_DISPLAY && KemuTabLaunch.enabled() && isTab(context, taskDisplay);
    }
}
