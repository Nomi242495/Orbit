package com.x320.coverscreen;

import android.graphics.Canvas;
import android.app.Notification;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.service.notification.StatusBarNotification;
import android.service.notification.NotificationListenerService;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Set;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Log;

import java.util.Calendar;
import java.util.Locale;
import java.text.SimpleDateFormat;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class ClockProbe implements IXposedHookLoadPackage {
    private static final String TAG = "X320Cover";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        // Log through both channels: early framework logs may not reach logcat.
        String entry = "Orbit DISPLAY v1.0 entry package=" + p.packageName
                + " process=" + p.processName + " uid=" + android.os.Process.myUid()
                + " pid=" + android.os.Process.myPid();
        XposedBridge.log(entry);
        Log.i(TAG, entry);
        if (!"com.android.systemui".equals(p.packageName)
                || !"com.android.systemui".equals(p.processName))
            return;

        installStatusTheme(p.classLoader);
        installSoftkeyTheme(p.classLoader);
        installLiveClock(p.classLoader);
        installNavigation(p.classLoader);
        installNotificationProbe(p.classLoader);
        installLockedAlertKeys(p.classLoader);
        installLockProbe(p.classLoader);
        installNativeHoldTheme(p.classLoader);
        installTwoKeyFinalFrame(p.classLoader);
        installTransitionSoftkeys(p.classLoader);
        installLockCommitRefresh(p.classLoader);
        installCallTheme(p.classLoader);
        installAlarmTheme(p.classLoader);
        installLocalDisplayTimeout(p.classLoader);
        installExteriorAutoLock(p.classLoader);
        installSoftwareDimming(p.classLoader);

        // Trace rendering without changing stock graphics or events.
        trace(p.classLoader, "RootView", "updateDisplay");
        trace(p.classLoader, "RootView", "writeToDisplay");
        trace(p.classLoader, "StatusBarView", "drawToDisplay");
        trace(p.classLoader, "ExternalUIStates", "drawSoftbar");
        trace(p.classLoader, "ExternalUIStates", "drawLeftSoft");
        trace(p.classLoader, "ContentView", "enqueMsgForHandler");

        // Preserve the working analog clock hook.
        try {
            Class<?> idle = Class.forName(
                "com.android.systemui.externaldisplay.IdleState",
                false, p.classLoader);

            XposedBridge.hookAllMethods(idle, "onDraw", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    noteIdleDraw(param.thisObject);
                }
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        for (Object arg : param.args) {
                            if (arg instanceof Canvas) {
                                drawClock((Canvas) arg);
                                noteIdleDraw(param.thisObject);
                                break;
                            }
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "Drawing failed", t);
                    }
                }
            });
            Log.i(TAG, "Dark clock hook installed");
        } catch (Throwable t) {
            Log.e(TAG, "Hook failed", t);
        }
    }

    // Call presentation only: no synthesized telephony/key actions.
    private final ThreadLocal<Object> nativeCallDraw = new ThreadLocal<>();
    private final ThreadLocal<Object> pendingCallDraw = new ThreadLocal<>();
    private final ThreadLocal<Boolean> nonCallDraw = new ThreadLocal<>();
    private volatile Object lastNativeCallState;
    private Field callTitleField, callNameField, callNumberField, callDurationField,
        callLeftField, callRightField, callShowField;
    private Method callIdMethod;
    // Shared between native drawing threads. Never hold this monitor while
    // invoking RootView.updateDisplay (which has its own drawing lock).
    private Object callRoot;
    private Object callModel;
    private boolean callSeenLive, callEnded, callIdleCommitted;
    private long callTimerAnchor = -1L, callTimerBaseSeconds;
    private int lastReportedCallStatus = -99;
    private long lastCallRefreshSecond = -1L;
    private long callMismatchSince = -1L;
    private boolean callWatchPosted;
    private long callEpoch;
    private static final int CALL_UNKNOWN=-1, CALL_IDLE=0, CALL_RINGING=1,
        CALL_OFFHOOK=2, CALL_TELECOM_ONLY=3;

    private int actualCallStatus(Object root) {
        Context ctx;
        try { ctx=(Context)hudField(root,"mContext"); }
        catch(Throwable t) { return CALL_UNKNOWN; }
        if(ctx==null) return CALL_UNKNOWN;
        int phoneState=-1; Boolean inCall=null;
        try {
            android.telephony.TelephonyManager phone=(android.telephony.TelephonyManager)
                ctx.getSystemService(Context.TELEPHONY_SERVICE);
            if(phone!=null) phoneState=phone.getCallState();
        } catch(Throwable t) { once("callui:phone-status", "CALLUI phone state unavailable"); }
        try {
            android.telecom.TelecomManager telecom=(android.telecom.TelecomManager)
                ctx.getSystemService(Context.TELECOM_SERVICE);
            if(telecom!=null) inCall=telecom.isInCall();
        } catch(Throwable t) { once("callui:telecom-status", "CALLUI telecom state unavailable"); }
        if(phoneState==android.telephony.TelephonyManager.CALL_STATE_RINGING) return CALL_RINGING;
        if(phoneState==android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) return CALL_OFFHOOK;
        if(Boolean.TRUE.equals(inCall)) return CALL_TELECOM_ONLY;
        if(phoneState==android.telephony.TelephonyManager.CALL_STATE_IDLE || Boolean.FALSE.equals(inCall)) return CALL_IDLE;
        return CALL_UNKNOWN;
    }
    private synchronized void resetCallSession(Object root) {
        callRoot=root; callModel=null; callSeenLive=false; callEnded=false; callIdleCommitted=false;
        callTimerAnchor=-1L; callTimerBaseSeconds=0L; lastCallRefreshSecond=-1L;
        lastReportedCallStatus=-99; callMismatchSince=-1L; ++callEpoch;
    }
    private synchronized void observeCall(Object root,Object state,int status) {
        if(callRoot!=root) resetCallSession(root);
        if(status!=lastReportedCallStatus) {
            Log.i(TAG,"CALLUI lifecycle status="+status+" previous="+lastReportedCallStatus);
            // A new ringing/offhook transition can start a new call. Repeated
            // old CallState draws alone cannot resurrect a finished call.
            if((callEnded || callIdleCommitted) && (status==CALL_RINGING || status==CALL_OFFHOOK
                        || status==CALL_TELECOM_ONLY && lastReportedCallStatus==CALL_IDLE && state!=null)
                    && (lastReportedCallStatus==CALL_IDLE || lastReportedCallStatus==CALL_UNKNOWN
                        || status==CALL_RINGING && lastReportedCallStatus!=CALL_RINGING)) {
                resetCallSession(root);
            }
            lastReportedCallStatus=status;
        }
        if(status>CALL_IDLE && !callEnded && !callIdleCommitted) callSeenLive=true;
        if(status==CALL_IDLE && callSeenLive && !callEnded) {
            callEnded=true; ++callEpoch;
            Log.i(TAG,"CALLUI disconnect latched; stale frames will stay dismissed");
        }
        if(state!=null && !callEnded && !callIdleCommitted) callModel=state;
    }
    private synchronized boolean callDismissed(Object root) {
        return callRoot==root && (callEnded || callIdleCommitted);
    }
    private synchronized void commitNonCallFrame(Object root, int status, boolean idle) {
        if(callRoot!=root || callModel==null) return;
        if(idle && (status==CALL_IDLE || callEnded || status==CALL_UNKNOWN || status==CALL_TELECOM_ONLY)) {
            callIdleCommitted=true; callEnded=true; ++callEpoch;
            lastReportedCallStatus=status;
            Log.i(TAG,"CALLUI native idle committed; dismissal retained");
            callModel=null;
        }
    }
    private long parseCallDuration(String raw) {
        if(raw==null || !raw.trim().matches("[0-9]{1,3}:[0-9]{2}(:[0-9]{2})?")) return -1L;
        long seconds=0L;
        for(String part:raw.trim().split(":")) seconds=seconds*60L+Long.parseLong(part);
        return seconds;
    }
    private synchronized String advancingCallDuration(String raw,String title,String left,String right,int status) {
        if(callThemeAction(left)==1 || callThemeAction(right)==1 || status==CALL_RINGING) return null;
        long nativeSeconds=parseCallDuration(raw);
        String heading=title==null?"":title.toLowerCase(Locale.ROOT);
        boolean connected=nativeSeconds>=0 || callThemeAction(left)==3 || callThemeAction(right)==3
            || heading.contains("connected") || heading.contains("in call") || heading.contains("ongoing")
            || heading.contains("active call");
        // OFFHOOK alone also includes outgoing dialing; require a native
        // connected indication before starting an otherwise unseeded timer.
        if(!connected && callTimerAnchor<0L) return raw;
        if(status==CALL_IDLE && callEnded) return raw;
        long now=SystemClock.elapsedRealtime();
        if(callTimerAnchor<0L) {
            callTimerAnchor=now; callTimerBaseSeconds=Math.max(0L,nativeSeconds);
            Log.i(TAG,"CALLUI elapsed timer anchored; native duration valid="+(nativeSeconds>=0));
        } else if(nativeSeconds>callTimerBaseSeconds+(now-callTimerAnchor)/1000L) {
            callTimerAnchor=now; callTimerBaseSeconds=nativeSeconds;
        }
        long elapsed=callTimerBaseSeconds+(now-callTimerAnchor)/1000L;
        return elapsed>=3600L?String.format(Locale.ROOT,"%d:%02d:%02d",elapsed/3600L,(elapsed/60L)%60L,elapsed%60L)
            :String.format(Locale.ROOT,"%02d:%02d",elapsed/60L,elapsed%60L);
    }
    private Bitmap dismissedCallClock() {
        Bitmap b=Bitmap.createBitmap(128,140,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(b); c.drawColor(themeBg()); drawClock(c);
        // No navigation claims before the native idle state accepts keys.
        return b;
    }
    private Bitmap currentCallFrame(Object state,int status) throws IllegalAccessException {
        boolean show=callShowField.getBoolean(state);
        String left=show?callFieldText(callLeftField,state):null;
        String right=show?callFieldText(callRightField,state):null;
        String title=callFieldText(callTitleField,state);
        String raw=callFieldText(callDurationField,state);
        int leftAction=callThemeAction(left), rightAction=callThemeAction(right);
        boolean durationValid=parseCallDuration(raw)>=0;
        once("callui:sample:"+status+":"+leftAction+":"+rightAction+":"+durationValid,
            "CALLUI sample status="+status+" actions="+leftAction+":"+rightAction+" durationValid="+durationValid);
        String duration=advancingCallDuration(raw,title,left,right,status);
        if(duration==null && status!=CALL_RINGING && callThemeAction(left)!=1 && callThemeAction(right)!=1)
            duration=raw;
        Bitmap frame=Bitmap.createBitmap(128,140,Bitmap.Config.ARGB_8888);
        drawNativeCall(new Canvas(frame),title,callFieldText(callNameField,state),
            callFieldText(callNumberField,state),duration,left,right);
        return frame;
    }
    private synchronized void scheduleCallWatch() {
        if(liveHandler!=null && !callWatchPosted) {
            callWatchPosted=true; liveHandler.postDelayed(callWatch,100L);
        }
    }
    private final Runnable callWatch=new Runnable() {
        @Override public void run() {
            Object root,state; long epoch;
            synchronized(ClockProbe.this) {
                callWatchPosted=false; root=callRoot; state=callModel; epoch=callEpoch;
            }
            if(root==null || state==null) return;
            try {
                if(!displayOnField.getBoolean(root)) return;
                int status=actualCallStatus(root);
                observeCall(root,null,status);
                int screen=screenIdField.getInt(root);
                int nativeId=((Number)callIdMethod.invoke(state)).intValue();
                if(screen!=nativeId) {
                    // A transient ID mismatch must not permanently kill the
                    // timer. Wait for a real native idle commit instead.
                    synchronized(ClockProbe.this) {
                        if(callIdleCommitted || callModel==null) return;
                        long now=SystemClock.elapsedRealtime();
                        if(callMismatchSince<0L) callMismatchSince=now;
                        if(now-callMismatchSince>5000L) {
                            Log.i(TAG,"CALLUI watcher suspended outside call screen"); return;
                        }
                    }
                    scheduleCallWatch(); return;
                }
                synchronized(ClockProbe.this) { callMismatchSince=-1L; }
                boolean dismissed=callDismissed(root);
                long second=SystemClock.elapsedRealtime()/1000L;
                boolean draw;
                synchronized(ClockProbe.this) {
                    draw=second!=lastCallRefreshSecond || epoch!=callEpoch;
                    if(draw) lastCallRefreshSecond=second;
                    epoch=callEpoch; state=callModel;
                }
                if(draw && state!=null && !syntheticUpdate) {
                    Bitmap frame=dismissed?dismissedCallClock():currentCallFrame(state,status);
                    boolean valid;
                    synchronized(ClockProbe.this) { valid=epoch==callEpoch && callRoot==root && !callIdleCommitted; }
                    if(valid && screenIdField.getInt(root)==nativeId && displayOnField.getBoolean(root)) {
                        syntheticUpdate=true;
                        try { updateMethod.invoke(root,frame,1); }
                        finally { syntheticUpdate=false; }
                        once(dismissed?"callui:dismiss-refresh":"callui:refresh-v2",
                            dismissed?"CALLUI dismissed clock refreshed":"CALLUI independent frame refresh running");
                    }
                }
                scheduleCallWatch();
            } catch(Throwable t) { Log.w(TAG,"CALLUI watcher failed",t); }
        }
    };

    private void installCallTheme(ClassLoader loader) {
        try {
            Class<?> call=Class.forName("com.android.systemui.externaldisplay.CallState",false,loader);
            Class<?> states=Class.forName("com.android.systemui.externaldisplay.ExternalUIStates",false,loader);
            Class<?> root=Class.forName("com.android.systemui.externaldisplay.RootView",false,loader);
            callTitleField=call.getDeclaredField("mCallTitle");
            callNameField=call.getDeclaredField("mCallerName");
            callNumberField=call.getDeclaredField("mCallerContactNumber");
            callDurationField=call.getDeclaredField("mDuration");
            callLeftField=states.getDeclaredField("mLeftText");
            callRightField=states.getDeclaredField("mRightText");
            callShowField=states.getDeclaredField("mShowExtSoftbar");
            callIdMethod=call.getMethod("getScreenId"); callIdMethod.setAccessible(true);
            for(Field f:new Field[]{callTitleField,callNameField,callNumberField,callDurationField,
                    callLeftField,callRightField,callShowField}) f.setAccessible(true);
            // Remember which state generated a bitmap even if updateDisplay is
            // invoked after onDraw returns. Explicit other states clear it.
            XposedBridge.hookAllMethods(call,"onDraw",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    p.setObjectExtra("x320.previousCall",nativeCallDraw.get());
                    nativeCallDraw.set(p.thisObject); pendingCallDraw.set(p.thisObject);
                    nonCallDraw.remove(); lastNativeCallState=p.thisObject;
                    once("callui:draw","CALLUI native CallState.onDraw reached");
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object previous=p.getObjectExtra("x320.previousCall");
                    if(previous==null) nativeCallDraw.remove(); else nativeCallDraw.set(previous);
                }
            });
            for(String name:new String[]{"IdleState","UnlockHintState","IncomingAlarmState","IncomingMsgState",
                    "MediaPlayState","VolumeState","CalllogListState","MessageContentState"}) {
                try {
                    Class<?> other=Class.forName("com.android.systemui.externaldisplay."+name,false,loader);
                    final boolean idle="IdleState".equals(name);
                    XposedBridge.hookAllMethods(other,"onDraw",new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            pendingCallDraw.remove(); nonCallDraw.set(idle);
                        }
                    });
                } catch(Throwable t) { Log.w(TAG,"CALLUI marker unavailable: "+name,t); }
            }
            XposedBridge.hookAllMethods(root,"updateDisplay",new XC_MethodHook(XC_MethodHook.PRIORITY_HIGHEST) {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length!=2 || !Integer.valueOf(1).equals(p.args[1]) || !(p.args[0] instanceof Bitmap)) return;
                    if(syntheticUpdate && Looper.myLooper()==Looper.getMainLooper()) return;
                    if(Boolean.TRUE.equals(p.getObjectExtra("x320.alarm.frame"))) {
                        pendingCallDraw.remove(); nonCallDraw.remove(); return;
                    }
                    try {
                        Object state=nativeCallDraw.get();
                        Object pending=pendingCallDraw.get(); pendingCallDraw.remove();
                        Boolean other=nonCallDraw.get(); nonCallDraw.remove();
                        int id=screenIdField.getInt(p.thisObject);
                        if(state==null && other!=null) {
                            if(other) p.setObjectExtra("x320.call.idle",Boolean.TRUE);
                            return;
                        }
                        if(state==null) state=pending;
                        if(state==null) {
                            Object candidate=lastNativeCallState;
                            if(candidate==null || id!=((Number)callIdMethod.invoke(candidate)).intValue()) return;
                            state=candidate;
                        }
                        Bitmap original=(Bitmap)p.args[0];
                        if(original.getWidth()!=128 || original.getHeight()!=140) return;
                        int status=actualCallStatus(p.thisObject);
                        observeCall(p.thisObject,state,status);
                        if(callDismissed(p.thisObject)) {
                            // If native idle already committed, discard stale
                            // call writes outright rather than overwriting home.
                            boolean committed;
                            synchronized(ClockProbe.this) { committed=callIdleCommitted; }
                            if(committed && id!=((Number)callIdMethod.invoke(state)).intValue()
                                    && ((Method)p.method).getReturnType()==Void.TYPE) p.setResult(null);
                            else p.args[0]=dismissedCallClock();
                            once("callui:stale-latched","CALLUI stale call frame blocked by lifecycle latch");
                        } else {
                            p.args[0]=currentCallFrame(state,status);
                            once("callui:first-frame-v2","CALLUI themed content including unlabeled first frame");
                        }
                        scheduleCallWatch();
                    } catch(Throwable t) { Log.w(TAG,"CALLUI rendering failed; native call retained",t); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if(!Boolean.TRUE.equals(p.getObjectExtra("x320.call.idle")) || p.hasThrowable()) return;
                    try { if(screenIdField.getInt(p.thisObject)==1)
                        commitNonCallFrame(p.thisObject,actualCallStatus(p.thisObject),true); }
                    catch(Throwable t) { Log.w(TAG,"CALLUI idle commit failed",t); }
                }
            });
            Log.i(TAG,"CALLUI v0.8.7.6 lifecycle and frame hooks installed");
        } catch(Throwable t) { Log.w(TAG,"CALLUI setup failed; native call retained",t); }
    }
    // Alarm presentation only. IncomingAlarmState owns snooze/dismiss and scheduling.
    private final ThreadLocal<Object> alarmDrawing = new ThreadLocal<>();
    private final ThreadLocal<Object> alarmPending = new ThreadLocal<>();
    private final ThreadLocal<Boolean> alarmOther = new ThreadLocal<>();
    private volatile Object lastAlarmModel;
    private volatile Object alarmRoot;
    private volatile Object alarmDismissModel;
    private int alarmRecoveryGeneration;

    // Only restore navigation after the native screen actually becomes idle.
    // A background-thread idle draw does not arm the ordinary live clock.
    private void recoverAlarmHome(Object root, Object model) {
        if(liveHandler==null || root==null) return;
        liveHandler.post(() -> {
            final int generation=++alarmRecoveryGeneration;
            final long deadline=SystemClock.uptimeMillis()+10000L;
            liveHandler.post(new Runnable() {
                @Override public void run() {
                    if(generation!=alarmRecoveryGeneration || alarmDismissModel!=model) return;
                    try {
                        if(!displayOnField.getBoolean(root)) return;
                        int screen=screenIdField.getInt(root);
                        if(screen==1) {
                            if(syntheticUpdate) { liveHandler.postDelayed(this,50L); return; }
                            menuPage=0; clearCallbackConfirmation(); clearPopup();
                            Bitmap frame=Bitmap.createBitmap(128,140,Bitmap.Config.ARGB_8888);
                            Canvas c=new Canvas(frame); c.drawColor(themeBg());
                            navRoot=root;
                            if(navigationAllowedFor(root)) drawUnlockedHome(c);
                            else drawLockPreview(c,root);
                            syntheticUpdate=true;
                            try { updateMethod.invoke(root,frame,1); }
                            finally { syntheticUpdate=false; }
                            liveRoot=root; liveFrame=frame; idleScreenId=1;
                            scheduleLive();
                            Log.i(TAG,"ALARMUI dismissed; native idle clock and timer restored");
                            return;
                        }
                        // Never paint over a call, unlock prompt, or other screen.
                        if(SystemClock.uptimeMillis()<deadline) liveHandler.postDelayed(this,75L);
                        else Log.i(TAG,"ALARMUI dismiss recovery expired; native screen="+screen);
                    } catch(Throwable t) { Log.w(TAG,"ALARMUI dismiss recovery failed",t); }
                }
            });
        });
    }

    private void installAlarmTheme(ClassLoader loader) {
        try {
            Class<?> alarm=Class.forName("com.android.systemui.externaldisplay.IncomingAlarmState",false,loader);
            Class<?> states=Class.forName("com.android.systemui.externaldisplay.ExternalUIStates",false,loader);
            Class<?> root=Class.forName("com.android.systemui.externaldisplay.RootView",false,loader);
            final Field time=alarm.getDeclaredField("mAlarmTime"), title=alarm.getDeclaredField("mAlarmTitle");
            final Field left=states.getDeclaredField("mLeftText"), right=states.getDeclaredField("mRightText"),
                show=states.getDeclaredField("mShowExtSoftbar");
            for(Field f:new Field[]{time,title,left,right,show}) f.setAccessible(true);
            final Method alarmId=alarm.getMethod("getScreenId"); alarmId.setAccessible(true);
            XposedBridge.hookAllMethods(alarm,"onDraw",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    p.setObjectExtra("x320.alarm.previous",alarmDrawing.get());
                    alarmDrawing.set(p.thisObject); alarmPending.set(p.thisObject);
                    alarmOther.remove(); lastAlarmModel=p.thisObject;
                    once("alarmui:draw","ALARMUI native alarm draw reached");
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object previous=p.getObjectExtra("x320.alarm.previous");
                    if(previous==null) alarmDrawing.remove(); else alarmDrawing.set(previous);
                }
            });
            XposedBridge.hookAllMethods(alarm,"softKeyClicked",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        for(Object arg:p.args) if(arg instanceof android.view.KeyEvent) {
                            android.view.KeyEvent k=(android.view.KeyEvent)arg;
                            if(k.getAction()!=android.view.KeyEvent.ACTION_UP) continue;
                            String label=k.getKeyCode()==323?callFieldText(left,p.thisObject):
                                k.getKeyCode()==324?callFieldText(right,p.thisObject):null;
                            if(alarmAction(label)==1) p.setObjectExtra("x320.alarm.dismiss",Boolean.TRUE);
                        }
                    } catch(Throwable t) { Log.w(TAG,"ALARMUI dismiss observation failed",t); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if(p.hasThrowable() || !Boolean.TRUE.equals(p.getObjectExtra("x320.alarm.dismiss"))) return;
                    alarmDismissModel=p.thisObject;
                    Log.i(TAG,"ALARMUI native dismiss key delivered; waiting for idle");
                    recoverAlarmHome(alarmRoot,p.thisObject);
                }
            });
            for(String name:new String[]{"IdleState","UnlockHintState","CallState","IncomingMsgState",
                    "MediaPlayState","VolumeState","CalllogListState","MessageContentState","ResultState"}) {
                try {
                    Class<?> other=Class.forName("com.android.systemui.externaldisplay."+name,false,loader);
                    XposedBridge.hookAllMethods(other,"onDraw",new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            alarmPending.remove(); alarmOther.set(Boolean.TRUE);
                        }
                    });
                } catch(Throwable t) { Log.w(TAG,"ALARMUI marker unavailable: "+name,t); }
            }
            XposedBridge.hookAllMethods(root,"updateDisplay",new XC_MethodHook(XC_MethodHook.PRIORITY_HIGHEST+1) {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length!=2 || !Integer.valueOf(1).equals(p.args[1]) || !(p.args[0] instanceof Bitmap)) return;
                    if(syntheticUpdate && Looper.myLooper()==Looper.getMainLooper()) return;
                    try {
                        Object state=alarmDrawing.get(), pending=alarmPending.get();
                        alarmPending.remove();
                        Boolean other=alarmOther.get(); alarmOther.remove();
                        if(state==null && Boolean.TRUE.equals(other)) return;
                        int id=screenIdField.getInt(p.thisObject);
                        if(state==null) state=pending;
                        if(state==null) {
                            Object candidate=lastAlarmModel;
                            if(candidate==null || id!=((Number)alarmId.invoke(candidate)).intValue()) return;
                            state=candidate;
                        }
                        // A deferred alarm bitmap must not replace a different native screen.
                        if(id!=((Number)alarmId.invoke(state)).intValue()
                                && (alarmDrawing.get()==null || alarmDismissModel==state)) return;
                        alarmRoot=p.thisObject;
                        Bitmap original=(Bitmap)p.args[0];
                        if(original.getWidth()!=128 || original.getHeight()!=140) return;
                        String l=show.getBoolean(state)?callFieldText(left,state):null;
                        String r=show.getBoolean(state)?callFieldText(right,state):null;
                        Bitmap frame=Bitmap.createBitmap(128,140,Bitmap.Config.ARGB_8888);
                        drawAlarmFrame(new Canvas(frame),callFieldText(time,state),callFieldText(title,state),l,r);
                        p.args[0]=frame;
                        p.setObjectExtra("x320.alarm.frame",Boolean.TRUE);
                        // Do not let stale idle/unlock markers repaint an alarm frame.
                        pendingIdle.remove(); pendingUnlockDraw.remove();
                        once("alarmui:frame:"+alarmAction(l)+":"+alarmAction(r),
                            "ALARMUI custom frame actions="+alarmAction(l)+":"+alarmAction(r));
                    } catch(Throwable t) { Log.w(TAG,"ALARMUI render failed; native alarm retained",t); }
                }
            });
            Log.i(TAG,"ALARMUI v0.8.8.1 final bitmap hook installed");
        } catch(Throwable t) { Log.w(TAG,"ALARMUI setup failed; native alarm retained",t); }
    }
    private int alarmAction(String label) {
        if(label==null) return 0;
        String s=label.trim().toLowerCase(Locale.ROOT);
        if(s.equals("dismiss") || s.equals("stop") || s.equals("turn off") || s.equals("cancel")) return 1;
        if(s.equals("snooze")) return 2;
        return 0;
    }
    private void drawAlarmFrame(Canvas c,String time,String title,String left,String right) {
        loadCoverPreferences(); if(horizonUI){horizon.alarm(c,time,title,left,right);return;}
        c.drawColor(themeBg());
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextAlign(Paint.Align.CENTER); p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setColor(isLight()?0xff875000:0xffffb020); p.setTextSize(11); c.drawText("ALARM",64,14,p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2.4f); p.setStrokeCap(Paint.Cap.ROUND);
        c.drawCircle(64,44,18,p);
        c.drawLine(64,32,64,44,p); c.drawLine(64,44,73,49,p);
        c.drawLine(44,25,51,19,p); c.drawLine(77,19,84,25,p);
        c.drawLine(51,59,46,66,p); c.drawLine(77,59,82,66,p);
        p.setStyle(Paint.Style.FILL); p.setColor(themeInk()); p.setTextSize(26);
        String displayTime=time==null || time.trim().isEmpty()?"Alarm":time;
        while(p.measureText(displayTime)>120 && p.getTextSize()>12) p.setTextSize(p.getTextSize()-1);
        c.drawText(fitAlertText(displayTime,p,120),64,88,p);
        p.setTypeface(Typeface.DEFAULT); p.setColor(themeMuted()); p.setTextSize(11);
        if(title!=null && !title.trim().isEmpty()) c.drawText(fitAlertText(title,p,120),64,105,p);
        drawAlarmButton(c,p,left,3,62); drawAlarmButton(c,p,right,66,125);
    }
    private void drawAlarmButton(Canvas c,Paint p,String label,int x,int end) {
        if(label==null || label.trim().isEmpty()) return;
        int action=alarmAction(label);
        if(horizonUI){horizon.action(c,label,x,end,action==1?(isLight()?0xffb92c39:0xffff454f):action==2?(isLight()?0xff875000:0xffffb020):softkeyInk());return;}
        p.setColor(action==1?0xffb92c39:action==2?0xffa96b12:themeSurface());
        c.drawRoundRect(x,120,end,138,horizonUI?1:3,horizonUI?1:3,p);
        if(horizonUI){p.setColor(action==0||action==3?accentColor():0xffffffff);c.drawRect(x+2,136,end-2,137,p);}
        p.setColor(action==0 || action==3 ? softkeyInk() : 0xffffffff); p.setTextSize(10); p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(fitAlertText(label,p,end-x-4),(x+end)/2f,132,p);
    }

    private String callFieldText(Field field,Object state) throws IllegalAccessException {
        Object value=field.get(state);
        return value instanceof CharSequence || value instanceof Number ? value.toString() : null;
    }
    // Classify only known English native actions; never invent or reassign a button.
    private int callThemeAction(String label) {
        if(label==null) return 0;
        String s=label.trim().toLowerCase(Locale.ROOT);
        if(s.equals("answer") || s.equals("accept")) return 1;
        if(s.equals("decline") || s.equals("reject") || s.equals("end") || s.equals("end call") || s.equals("hang up") || s.equals("ignore") || s.equals("disconnect")) return 2;
        if(s.equals("mute") || s.equals("unmute") || s.equals("speaker")) return 3;
        return 0;
    }
    private void drawNativeCall(Canvas c,String title,String name,String number,String duration,String left,String right) {
        loadCoverPreferences(); if(horizonUI){horizon.call(c,title,name,number,duration,left,right);return;}
        c.drawColor(themeBg());
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextAlign(Paint.Align.CENTER); p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setColor(isLight()?0xff087539:0xff21c769); p.setTextSize(10);
        boolean incoming=callThemeAction(left)==1 || callThemeAction(right)==1;
        String heading=title==null || title.trim().isEmpty() ? (incoming?"Incoming call":"Call") : title;
        c.drawText(fitAlertText(heading,p,120),64,14,p);
        p.setColor(0xff263e53); c.drawCircle(64,46,23,p);
        p.setColor(0xff8bb3d4); c.drawCircle(64,39,8,p);
        c.drawRoundRect(48,49,80,62,7,7,p);
        p.setColor(themeInk()); p.setTextSize(14);
        loadCoverPreferences();
        if(hideCallIdentity) { name="Private caller"; number=null; }
        String caller=name==null || name.trim().isEmpty()?number:name;
        if(caller==null || caller.trim().isEmpty()) caller="Unknown caller";
        c.drawText(fitAlertText(caller,p,120),64,85,p);
        p.setTypeface(Typeface.DEFAULT); p.setTextSize(10); p.setColor(themeMuted());
        if(number!=null && !number.equals(caller)) c.drawText(fitAlertText(number,p,120),64,99,p);
        if(!incoming && duration!=null && !duration.trim().isEmpty()) {
            p.setColor(isLight()?0xff087539:0xff21c769); p.setTextSize(12);
            c.drawText(fitAlertText(duration,p,120),64,114,p);
        }
        drawNativeCallButton(c,p,left,3,62);
        drawNativeCallButton(c,p,right,66,125);
    }
    private void drawNativeCallButton(Canvas c,Paint p,String label,int x,int end) {
        if(label==null || label.trim().isEmpty()) return;
        int action=callThemeAction(label);
        if(horizonUI){horizon.action(c,label,x,end,action==1?(isLight()?0xff087539:0xff21c769):action==2?(isLight()?0xffb92c39:0xffff454f):softkeyInk());return;}
        p.setColor(action==1?0xff168c45:action==2?0xffb92c39:themeSurface());
        c.drawRoundRect(x,120,end,138,horizonUI?1:3,horizonUI?1:3,p);
        if(horizonUI){p.setColor(action==0||action==3?accentColor():0xffffffff);c.drawRect(x+2,136,end-2,137,p);}
        p.setColor(action==0 || action==3 ? softkeyInk() : 0xffffffff); p.setTextSize(10); p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(fitAlertText(label,p,end-x-4),(x+end)/2f,132,p);
    }

    // Use SystemUI's existing listener; never read message text.
    private volatile NotificationListenerService orbitListener;
    private boolean lockedAlerts;
    private String alertActionKey;
    private boolean alertClearAll;
    private final java.util.HashSet<String> alertActionKeys=new java.util.HashSet<>();
    private final java.util.Set<Integer> lockedAlertKeys = new java.util.HashSet<>();

    private boolean refreshActiveAlerts() {
        NotificationListenerService listener = orbitListener;
        if (listener == null) return false;
        try {
            StatusBarNotification[] snapshot = listener.getActiveNotifications();
            if (snapshot == null) return false;
            NotificationListenerService.RankingMap ranking = listener.getCurrentRanking();
            java.util.LinkedHashMap<String,CoverAlert> fresh = new java.util.LinkedHashMap<>();
            java.util.Arrays.sort(snapshot, java.util.Comparator.comparingLong(StatusBarNotification::getPostTime));
            for (StatusBarNotification sbn : snapshot) {
                if (eligibleNotification(sbn,ranking)) fresh.put(sbn.getKey(), new CoverAlert(sbn,lockIdentityEligible(sbn,ranking),lockVisibility(sbn,ranking)));
            }
            while(fresh.size()>MAX_ALERTS) fresh.remove(fresh.keySet().iterator().next());
            activeAlerts.clear(); activeAlerts.putAll(fresh);
            alertSelection=Math.max(0,Math.min(alertSelection,visibleAlerts().size()-1));
            if(alertActionKey!=null && !fresh.containsKey(alertActionKey)) {alertDetail=false;alertActionKey=null;}
            Log.i(TAG,"ALERTS snapshot count="+fresh.size());
            return true;
        } catch(Throwable t) { Log.w(TAG,"ALERTS snapshot failed",t); return false; }
    }
    private java.util.ArrayList<CoverAlert> visibleAlerts() {
        java.util.ArrayList<CoverAlert> rows=new java.util.ArrayList<>();
        boolean unlocked=alertNamesAllowed();
        for(CoverAlert a:activeAlerts.values()) if(unlocked || a.identityOnLock) rows.add(a);
        java.util.Collections.reverse(rows); return rows;
    }
    private void alertKey(int key,boolean held) {
        if(key==323) { if(alertDetail){if(alertDismissMenu){alertDismissMenu=false;}else{alertDetail=false;alertActionKey=null;}} else if(lockedAlerts){lockedAlerts=false;} else menuPage=1; return; }
        if(!alertListAllowed()) return;
        java.util.ArrayList<CoverAlert> rows=visibleAlerts();
        if(rows.isEmpty()) {alertDetail=false;return;}
        alertSelection=Math.max(0,Math.min(alertSelection,rows.size()-1));
        if(!alertDetail) {
            if(held){alertDetail=true;alertDismissMenu=false;alertTextPage=0;alertActionKey=rows.get(alertSelection).key;alertClearAll=false;alertActionKeys.clear();for(CoverAlert a:rows)alertActionKeys.add(a.key);}
            else alertSelection=(alertSelection+1)%rows.size();
        } else if(!alertDismissMenu) {
            if(held){alertDismissMenu=true;alertClearAll=false;}
            else {for(CoverAlert a:rows)if(a.key.equals(alertActionKey)){alertTextPage=(alertTextPage+1)%Math.max(1,(alertLines(a).size()+5)/6);break;}}
        } else if(!held) alertClearAll=!alertClearAll;
        else dismissAlerts();
    }
    private void dismissAlerts() {
        final NotificationListenerService listener=orbitListener;
        if(!alertListAllowed() || listener==null) return;
        final boolean all=alertClearAll;
        final String selected=alertActionKey;
        final java.util.HashSet<String> targets=new java.util.HashSet<>();
        if(all) targets.addAll(alertActionKeys); else if(selected!=null) targets.add(selected);
        if(targets.isEmpty() || !refreshActiveAlerts() || !alertListAllowed()) return;
        final java.util.HashSet<String> requested=new java.util.HashSet<>();
        for(CoverAlert a:visibleAlerts()) {
            if(!targets.contains(a.key) || !a.sbn.isClearable() || a.sbn.isOngoing()) continue;
            try {
                listener.cancelNotification(a.key);
                requested.add(a.key);
            } catch(Throwable t){Log.w(TAG,"ALERTS Android dismissal request failed",t);}
        }
        alertDetail=false;alertDismissMenu=false;alertActionKey=null;alertActionKeys.clear();clearPopup();
        Log.i(TAG,"ALERTS Android dismissal requested count="+requested.size());
        // Cancellation is asynchronous. Keep Android as the source of truth:
        // never optimistically remove an entry that Android still reports active.
        liveHandler.postDelayed(()->verifyAndroidDismissal(listener,requested,0),250L);
    }
    private void verifyAndroidDismissal(NotificationListenerService listener,java.util.Set<String> requested,int attempt) {
        if(listener!=orbitListener)return;
        int remaining=-1;
        try {
            StatusBarNotification[] current=listener.getActiveNotifications();
            if(current!=null){remaining=0;for(StatusBarNotification sbn:current)if(requested.contains(sbn.getKey()))remaining++;}
        }catch(Throwable t){Log.w(TAG,"ALERTS Android dismissal verification unavailable",t);}
        refreshActiveAlerts();redrawAlertsIfVisible();
        if(remaining==0){Log.i(TAG,"ALERTS Android dismissal confirmed count="+requested.size());return;}
        if(attempt<3)liveHandler.postDelayed(()->verifyAndroidDismissal(listener,requested,attempt+1),500L);
        else Log.w(TAG,"ALERTS Android dismissal unconfirmed remaining="+remaining);
    }
    private boolean lockedAlertAllowed(Object root) {
        return lockPreviewAllowed(root) && notificationPolicyAllows(root);
    }
    private void drawLockedAlertPanel(Canvas c) {
        c.drawColor(themeBg()); Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        horizon.text(c,p,"Notifications",6,14,13,themeInk(),true,Paint.Align.LEFT,116);
        p.setTextSize(11); drawAlertList(c,p);
        horizon.softkeys(c,"Back",alertDetail&&!alertDismissMenu?"Page / Hold": "Next / Hold");
    }
    private void installLockedAlertKeys(ClassLoader loader) {
        try {
            Class<?> esc=Class.forName("com.android.systemui.externaldisplay.RootView$ESC",false,loader);
            XposedBridge.hookAllMethods(esc,"softkeyClicked",new XC_MethodHook(100) {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length==0 || !(p.args[0] instanceof android.view.KeyEvent)) return;
                    android.view.KeyEvent e=(android.view.KeyEvent)p.args[0]; int key=e.getKeyCode();
                    if(key!=323 && key!=324) return;
                    Object root=navRoot;
                    boolean allowed=lockedAlertAllowed(root)&&canTick()&&!popupVisibleFor(root);
                    if(twoKeyUnlock() && !lockedAlerts && key==324) {
                        lockedAlertKeys.remove(key);
                        return; // Never consume the native unlock gesture on the lock screen.
                    }
                    if(e.getAction()==android.view.KeyEvent.ACTION_DOWN) {
                        if(!allowed || (!lockedAlerts && (key!=323 || orbitListener==null))) return;
                        lockedAlertKeys.add(key);p.setResult(null);return;
                    }
                    if(e.getAction()!=android.view.KeyEvent.ACTION_UP || !lockedAlertKeys.remove(key)) return;
                    p.setResult(null);
                    if(!allowed || e.isCanceled()) return;
                    boolean held=e.getEventTime()-e.getDownTime()>=500L;
                    liveHandler.post(()->{if(root!=navRoot||!lockedAlertAllowed(root)||!canTick())return;
                        if(!lockedAlerts){refreshActiveAlerts();lockedAlerts=true;rightHoldStart=-1L;alertDetail=false;alertActionKey=null;alertSelection=0;}
                        else alertKey(key,held);
                        redrawPopupFrame();scheduleLive();
                    });
                }
            });
        }catch(Throwable t){Log.w(TAG,"ALERTS locked keys unavailable",t);}
    }

    private void installNotificationProbe(ClassLoader loader) {
        try {
            Class<?> listener = Class.forName(
                "com.android.systemui.statusbar.NotificationListener", false, loader);
            XposedBridge.hookAllConstructors(listener,new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam p){if(p.thisObject instanceof NotificationListenerService) orbitListener=(NotificationListenerService)p.thisObject;}
            });
            XposedBridge.hookAllMethods(listener,"onListenerConnected",new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam p){if(p.thisObject instanceof NotificationListenerService){orbitListener=(NotificationListenerService)p.thisObject;liveHandler.post(()->{refreshActiveAlerts();redrawAlertsIfVisible();});}}
            });
            int count = 0;
            for (Method method : listener.getDeclaredMethods()) {
                final String name = method.getName();
                if (!name.equals("onNotificationPosted") &&
                        !name.equals("onNotificationRemoved")) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 0 || !android.service.notification.StatusBarNotification.class
                        .isAssignableFrom(types[0])) continue;
                // Overload delegation varies by firmware; repeated events are harmless here.
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.hasThrowable() || !(param.args[0] instanceof
                                    android.service.notification.StatusBarNotification)) return;
                            android.service.notification.StatusBarNotification sbn =
                                (android.service.notification.StatusBarNotification) param.args[0];
                            if(param.thisObject instanceof NotificationListenerService) orbitListener=(NotificationListenerService)param.thisObject;
                            Log.i(TAG, "NOTIFY " + (name.equals("onNotificationPosted")
                                ? "POST" : "REMOVE") + " package=" + sbn.getPackageName());
                            if (name.equals("onNotificationPosted")) {
                                NotificationListenerService.RankingMap ranking =
                                    param.args.length > 1 && param.args[1] instanceof NotificationListenerService.RankingMap
                                    ? (NotificationListenerService.RankingMap) param.args[1] : null;
                                final boolean eligible = eligibleNotification(sbn, ranking);
                                NotificationListenerService.Ranking interruption = new NotificationListenerService.Ranking();
                                final boolean mayInterrupt = ranking != null && ranking.getRanking(sbn.getKey(),interruption)
                                        && interruption.matchesInterruptionFilter();
                                final String key = sbn.getKey();
                                final String pkg = sbn.getPackageName();
                                final long posted = sbn.getPostTime();
                                final boolean identityOnLock = lockIdentityEligible(sbn, ranking);
                                if (liveHandler != null) liveHandler.post(() -> {
                                    if (eligible) {
                                        rememberAlert(sbn, identityOnLock, lockVisibility(sbn,ranking));
                                        if (mayInterrupt && ranking != null && interruption.getImportance() >= 3) startPopup(sbn, identityOnLock);
                                    } else if (ranking != null) forgetAlert(key);
                                    redrawAlertsIfVisible();
                                });
                            } else {
                                final String key = sbn.getKey();
                                if (liveHandler != null) liveHandler.post(() -> {
                                    forgetAlert(key);
                                    redrawAlertsIfVisible();
                                });
                            }
                        } catch (Throwable ignored) {
                            Log.w(TAG, "NOTIFY callback failed");
                        }
                    }
                });
                count++;
                Log.i(TAG, "NOTIFY hooked " + method.toGenericString());
            }
            Log.i(TAG, "NOTIFY v0.8.2 installed hooks=" + count);
        } catch (Throwable t) {
            Log.w(TAG, "NOTIFY setup failed; native notifications unchanged", t);
        }
    }

    // Preview only: do not alter the native exterior lock or Android keyguard.
    private boolean lockPreviewAllowed(Object root) {
        try {
            if (!navigationReady || root == null || !displayOnField.getBoolean(root)
                    || screenIdField.getInt(root) != 1 || !lockField.getBoolean(root)) return false;
            Object content = contentField.get(root);
            return content != null && contentLockField.getBoolean(content)
                && !unlockHintField.getBoolean(content);
        } catch (Throwable t) { return false; }
    }

    private static final long UNLOCK_HOLD_MS = 3000L;
    private boolean twoKeyUnlock() { return twoKeyUnlock(null); }
    private boolean twoKeyUnlock(Object source) {
        try {
            Context ctx=orbitContext;
            if(ctx==null && source!=null) {
                try { ctx=(Context)hudField(source,"mContext"); } catch(Throwable ignored) {}
            }
            if(ctx==null) ctx=(Context)hudField(navRoot!=null?navRoot:notificationRoot,"mContext");
            return ctx!=null && OrbitSettings.TWO_KEYS.equals(android.provider.Settings.Secure.getString(ctx.getContentResolver(),OrbitSettings.UNLOCK_METHOD));
        } catch(Throwable ignored) { return false; }
    }
    private volatile long rightHoldStart = -1L;
    private final ThreadLocal<Long> pendingUnlockDraw = new ThreadLocal<>();
    private volatile boolean nativeUnlockDone;
    // Null means no authoritative two-key hint callback has been observed.
    private static final class TwoKeyHint {
        final Object content;
        final int phase;
        final boolean done;
        final long when;
        TwoKeyHint(Object content,int phase,boolean done) {
            this.content=content; this.phase=phase; this.done=done;
            this.when=SystemClock.uptimeMillis();
        }
    }
    private volatile TwoKeyHint nativeTwoKeyHint;
    private final ThreadLocal<Boolean> nativeHintDrawing=new ThreadLocal<>();
    // Visual transition only; never authorize navigation from this signal.
    private volatile Object unlockConfirmedContent;
    private volatile long unlockConfirmedUntil;

    private boolean visualUnlockAllowed(Object root) {
        try {
            if (root == null || !navigationReady || !displayOnField.getBoolean(root)
                    || SystemClock.uptimeMillis() > unlockConfirmedUntil) return false;
            int id = screenIdField.getInt(root);
            Object content = contentField.get(root);
            return (id == 1 || id == 3) && content != null
                    && content == unlockConfirmedContent && !contentLockField.getBoolean(content);
        } catch (Throwable t) { return false; }
    }

    private void drawUnlockedHome(Canvas c) {
        if(lockedAlerts){lockedAlerts=false;alertDetail=false;alertActionKey=null;}
        drawClock(c);
        if(horizonUI){horizon.softkeys(c,"Menu","Alerts");return;}
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(themeBg()); c.drawRect(0, 120, 128, 140, p);
        p.setColor(horizonUI?(isLight()?0xffdddddd:0xff303030):themeSurface()); c.drawLine(4, 120, 124, 120, p);
        p.setColor(softkeyInk()); p.setTextSize(horizonUI?9:11); p.setTypeface(horizonUI?Typeface.DEFAULT:Typeface.DEFAULT_BOLD);
        c.drawText("Menu", 5, 134, p);
        p.setTextAlign(Paint.Align.RIGHT); c.drawText("Alerts", 123, 134, p);
    }

    // Track physical gestures independently of the transient renderer state.
    private long lastRightDown = -1L;
    private boolean rightReleased = true;

    private synchronized void observeRightHold(android.view.KeyEvent e) {
        if(twoKeyUnlock()){rightHoldStart=-1L;return;}
        long down = e.getDownTime();
        if (down < lastRightDown) return;
        if (e.getAction() == android.view.KeyEvent.ACTION_UP || e.isCanceled()) {
            if (down == lastRightDown && rightReleased) return;
            lastRightDown = down;
            rightReleased = true;
            rightHoldStart = -1L;
            requestHoldFrame();
            Log.i(TAG, "LOCKCOUNT release heldMs=" + (e.getEventTime() - down));
            return;
        }
        if (e.getAction() != android.view.KeyEvent.ACTION_DOWN) return;
        if (down == lastRightDown && (rightReleased || rightHoldStart >= 0)) return;
        // A repeat can recover a missed initial down, but never restart a
        // completed gesture or require the idle bitmap to already exist.
        if (down == lastRightDown) return;
        lastRightDown = down;
        rightReleased = false;
        nativeUnlockDone = false;
        rightHoldStart = Math.min(down, SystemClock.uptimeMillis());
        Log.i(TAG, "LOCKCOUNT start ageMs=" + (SystemClock.uptimeMillis() - rightHoldStart));
        requestHoldFrame();
    }

    // A native hint can be shown before the idle bitmap cache is ready, or
    // while the native screen ID temporarily changes from idle to unlock hint.
    // Keep this visual-only refresh independent of the ordinary idle timer.
    private boolean holdFrameAllowed(Object root) {
        try {
            if (!navigationReady || root == null || !displayOnField.getBoolean(root)
                    || lockedAlerts || !lockField.getBoolean(root)) return false;
            Object content = contentField.get(root);
            if (content == null || !contentLockField.getBoolean(content)) return false;
            int id = screenIdField.getInt(root);
            return id == 1 || (id == 3 && unlockHintField.getBoolean(content));
        } catch (Throwable t) { return false; }
    }

    private final Runnable holdFrameTick = new Runnable() {
        @Override public void run() {
            long start = rightHoldStart;
            if (twoKeyUnlock() || start < 0 || nativeUnlockDone || SystemClock.uptimeMillis() - start > UNLOCK_HOLD_MS + 500L) return;
            Object root = notificationRoot;
            if (holdFrameAllowed(root) && !syntheticUpdate) {
                try {
                    Bitmap frame = Bitmap.createBitmap(128, 140, Bitmap.Config.ARGB_8888);
                    drawLockPreview(new Canvas(frame), root);
                    syntheticUpdate = true;
                    updateMethod.invoke(root, frame, 1);
                } catch (Throwable t) { once("lockcount:refresh-error", "LOCKCOUNT visual refresh failed: " + t); }
                finally { syntheticUpdate = false; }
            }
            // Retry briefly if native wake/transition is not yet complete.
            if (rightHoldStart == start && !nativeUnlockDone)
                liveHandler.postDelayed(this, 120L);
        }
    };

    private void requestHoldFrame() {
        if (liveHandler == null) return;
        liveHandler.post(() -> {
            liveHandler.removeCallbacks(holdFrameTick);
            if (rightHoldStart >= 0 && !nativeUnlockDone) holdFrameTick.run();
            else if (!nativeUnlockDone && canTick() && !navigationAllowedFor(liveRoot)) {
                stopLive(false);
                redrawPopupFrame();
                scheduleLive();
            }
        });
    }

    // Firmware 900 may include a String between phase and done.
    // Only the native callback can confirm successful unlocking.
    private synchronized void observeNativeUnlockHint(Object content,int phase, boolean done) {
        nativeUnlockDone = done;
        boolean combo=twoKeyUnlock(content);
        nativeTwoKeyHint = combo ? new TwoKeyHint(content,phase,done) : null;
        Log.i(TAG,"LOCKUI1007 callback phase="+phase+" done="+done+" twoKey="+combo);
        if (done || combo) rightHoldStart = -1L;
        if (combo) return; // Never queue an idle refresh over the native two-key hint.
        if (!done && phase >= 1 && phase <= 3 && rightHoldStart < 0) {
            rightHoldStart = SystemClock.uptimeMillis() - (phase - 1) * 1000L;
            Log.i(TAG, "LOCKCOUNT recovered from native phase=" + phase);
        }
        requestHoldFrame();
    }

    // Observe the real external-display callback before Sonim handles locking.
    // Never consume a key or change any native lock state here.
    private void installNativeHoldTheme(ClassLoader loader) {
        try {
            Class<?> esc = Class.forName("com.android.systemui.externaldisplay.RootView$ESC", false, loader);
            XposedBridge.hookAllMethods(esc, "softkeyClicked", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.args[0] instanceof android.view.KeyEvent)) return;
                        android.view.KeyEvent e = (android.view.KeyEvent) param.args[0];
                        if(twoKeyUnlock()) {
                            int key=e.getKeyCode();
                            if(key==324 || key==323 || key==android.view.KeyEvent.KEYCODE_VOLUME_DOWN || e.getScanCode()==60)
                                Log.i(TAG,"TWO_KEYS key="+key+" scan="+e.getScanCode()+" action="+e.getAction()+" alerts="+lockedAlerts);
                            return;
                        }
                        if (e.getKeyCode() != 324 && e.getScanCode() != 60) return;
                        if (!lockedAlerts) observeRightHold(e);
                    } catch (Throwable t) { Log.w(TAG, "LOCKUI key observation failed", t); }
                }
            });
            Log.i(TAG, "LOCKUI native key callback installed");
        } catch (Throwable t) { Log.w(TAG, "LOCKUI key callback unavailable", t); }
        try {
            Class<?> hint = Class.forName("com.android.systemui.externaldisplay.UnlockHintState", false, loader);
            XposedBridge.hookAllMethods(hint, "onDraw", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    param.setObjectExtra("x320.hint.previous",nativeHintDrawing.get());
                    nativeHintDrawing.set(Boolean.TRUE);
                    if (Looper.myLooper() != Looper.getMainLooper()) return;
                    pendingIdle.remove();
                    pendingUnlockDraw.set(SystemClock.uptimeMillis());
                }
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.hasThrowable()) return;
                        boolean combo=twoKeyUnlock();
                        TwoKeyHint phase=nativeTwoKeyHint;
                        if(combo && phase==null) {
                            once("lockui1007:no-phase", "LOCKUI1007 native hint draw without callback phase");
                            return;
                        }
                        for (Object arg : param.args) {
                            if (arg instanceof Canvas) {
                                Canvas c = (Canvas) arg;
                                if (c.getWidth() == 128 && c.getHeight() == 140) {
                                    if(combo) {
                                        drawTwoKeyHint(c,phase.done);
                                        Log.i(TAG,"LOCKUI1007 source draw done="+phase.done+" clip="+c.getClipBounds());
                                    } else {
                                        drawUnlockConfirmation(c);
                                        once("lockui:direct-hint", "LOCKUI stock confirmation replaced at source");
                                    }
                                } else if(combo) Log.i(TAG,"LOCKUI1007 source canvas="+c.getWidth()+"x"+c.getHeight());
                                break;
                            }
                        }
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            pendingIdle.remove();
                            pendingUnlockDraw.set(SystemClock.uptimeMillis());
                        }
                    } catch (Throwable t) { Log.w(TAG, "LOCKUI direct confirmation draw failed", t); }
                    finally {
                        Object previous=param.getObjectExtra("x320.hint.previous");
                        if(Boolean.TRUE.equals(previous)) nativeHintDrawing.set(Boolean.TRUE);
                        else nativeHintDrawing.remove();
                    }
                }
            });
            Log.i(TAG, "LOCKUI confirmation renderer installed");
        } catch (Throwable t) { Log.w(TAG, "LOCKUI confirmation hook failed", t); }
    }

    // Final content-frame replacement runs after the other Orbit before-hooks.
    // It also handles native worker-thread writes and delayed bitmap submissions.
    // Never replace calls, alarms, idle, or a different ContentView's bitmap.
    private void installTwoKeyFinalFrame(ClassLoader loader) {
        try {
            Class<?> root=Class.forName("com.android.systemui.externaldisplay.RootView",false,loader);
            XposedBridge.hookAllMethods(root,"updateDisplay",new XC_MethodHook(XC_MethodHook.PRIORITY_LOWEST) {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length!=2 || !Integer.valueOf(1).equals(p.args[1])
                            || !(p.args[0] instanceof Bitmap) || syntheticUpdate) return;
                    try {
                        TwoKeyHint phase=nativeTwoKeyHint;
                        if(phase==null || !twoKeyUnlock(p.thisObject) || contentField==null || screenIdField==null) return;
                        if(Boolean.TRUE.equals(p.getObjectExtra("x320.alarm.frame"))) return;
                        Object content=contentField.get(p.thisObject);
                        if(content!=phase.content) return;
                        int id=screenIdField.getInt(p.thisObject);
                        boolean drawing=Boolean.TRUE.equals(nativeHintDrawing.get());
                        boolean marked=Boolean.TRUE.equals(p.getObjectExtra("x320.twoKey.mark"));
                        boolean showing=unlockHintField!=null && unlockHintField.getBoolean(content);
                        // The native hint's screen ID is 3. An in-progress onDraw
                        // can submit before RootView has committed the new ID.
                        if(id!=3 && !drawing) return;
                        if(!drawing && !marked && !showing
                                && !(phase.done && SystemClock.uptimeMillis()-phase.when<=2500L)) return;
                        Bitmap original=(Bitmap)p.args[0];
                        if(original.getWidth()!=128 || original.getHeight()!=140) {
                            once("lockui1007:size:"+original.getWidth()+"x"+original.getHeight(),
                                "LOCKUI1007 unexpected content size="+original.getWidth()+"x"+original.getHeight());
                            return;
                        }
                        Bitmap themed=Bitmap.createBitmap(128,140,Bitmap.Config.ARGB_8888);
                        drawTwoKeyHint(new Canvas(themed),phase.done);
                        if(nativeTwoKeyHint!=phase) return;
                        p.args[0]=themed;
                        Log.i(TAG,"LOCKUI1007 final frame done="+phase.done+" id="+id+" showing="+showing+" main="+(Looper.myLooper()==Looper.getMainLooper()));
                    } catch(Throwable t) { Log.w(TAG,"LOCKUI1007 final theme failed; stock retained",t); }
                }
            });
            Log.i(TAG,"LOCKUI1007 final frame hook installed");
        } catch(Throwable t) { Log.w(TAG,"LOCKUI1007 final hook unavailable",t); }
    }

    // Identify standalone softbar updates as well as full onDraw frames.
    // Do not theme or consume any events from calls, alarms or other states.
    private void installTransitionSoftkeys(ClassLoader loader) {
        try {
            Class<?> states = Class.forName("com.android.systemui.externaldisplay.ExternalUIStates", false, loader);
            Class<?> idle = Class.forName("com.android.systemui.externaldisplay.IdleState", false, loader);
            Class<?> hint = Class.forName("com.android.systemui.externaldisplay.UnlockHintState", false, loader);
            for (String method : new String[]{"drawSoftbar", "drawLeftSoft"}) {
                XposedBridge.hookAllMethods(states, method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (Looper.myLooper() != Looper.getMainLooper()) return;
                        if (idle.isInstance(param.thisObject)) {
                            noteIdleDraw(param.thisObject);
                        } else if (hint.isInstance(param.thisObject)) {
                            pendingIdle.remove();
                            pendingUnlockDraw.set(SystemClock.uptimeMillis());
                        } else {
                            pendingIdle.remove();
                            pendingUnlockDraw.remove();
                        }
                    }
                });
            }
            for (String name : new String[]{"CallState", "IncomingAlarmState", "IncomingMsgState",
                    "MediaPlayState", "VolumeState", "CalllogListState", "MessageContentState"}) {
                try {
                    Class<?> other = Class.forName("com.android.systemui.externaldisplay." + name, false, loader);
                    XposedBridge.hookAllMethods(other, "onDraw", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            pendingIdle.remove();
                            pendingUnlockDraw.remove();
                        }
                    });
                } catch (Throwable t) { Log.w(TAG, "LOCKUI state marker unavailable: " + name, t); }
            }
            Log.i(TAG, "LOCKUI v0.7.3.5 transition softkey hooks installed");
        } catch (Throwable t) { Log.w(TAG, "LOCKUI transition hook failed", t); }
    }

    // Concept A: theme the firmware's two-key hint, never the key handling.
    // The real HUD is a separate 128x20 region and is not duplicated here.
    private void drawTwoKeyHint(Canvas c, boolean done) {
        loadCoverPreferences();
        int saved = c.save();
        try {
            c.scale(c.getWidth() / 128f, c.getHeight() / 140f);
            c.clipRect(0, 0, 128, 140);
            c.drawColor(themeBg());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            int color = accentColor();
            // Content area starts immediately below the independent status bar.
            horizon.line(c,p,4,1,124,horizon.divider());
            horizon.line(c,p,4,121,124,horizon.divider());
            p.setColor(color); p.setAlpha(36);
            c.drawCircle(64,43,21,p);
            p.setAlpha(255); p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(done?2.7f:2f);
            if (done) {
                android.graphics.Path check = new android.graphics.Path();
                check.moveTo(53,43); check.lineTo(61,51); check.lineTo(76,35);
                c.drawPath(check,p);
            } else {
                c.drawRoundRect(53,39,75,55,3,3,p);
                c.drawArc(58,27,70,39,180,180,false,p);
                c.drawLine(58,33,58,39,p); c.drawLine(70,33,70,39,p);
                c.drawLine(64,45,64,49,p);
            }
            p.setStyle(Paint.Style.FILL);
            horizon.text(c,p,done?"Unlocked":"Volume Down",64,79,done?16:13,
                    themeInk(),true,Paint.Align.CENTER,120);
            horizon.text(c,p,done?"Ready to use":"Press to unlock",64,94,10,
                    themeMuted(),false,Paint.Align.CENTER,120);
            horizon.text(c,p,"Dismiss",122,134,9,softkeyInk(),false,Paint.Align.RIGHT,66);
        } finally { c.restoreToCount(saved); }
    }

    // Keep the clock on screen instead of displaying an unlock confirmation.
    // Native keyguard still controls when navigation is actually available.
    private void drawUnlockConfirmation(Canvas c) {
        if (visualUnlockAllowed(navRoot)) { drawUnlockedHome(c); return; }
        if (!nativeUnlockDone) {
            drawLockPreview(c, navRoot);
            return;
        }
        drawClock(c);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(themeBg()); c.drawRect(0, 120, 128, 140, p);
        p.setColor(horizonUI?(isLight()?0xffdddddd:0xff303030):themeSurface()); c.drawLine(4, 120, 124, 120, p);
        p.setColor(softkeyInk()); p.setTextSize(horizonUI?9:11); p.setTypeface(horizonUI?Typeface.DEFAULT:Typeface.DEFAULT_BOLD);
        // Keep the confirmation frame neutral until the native idle state returns.
        // Do not claim the keys are unlocked until the native controller agrees.
    }

    private void drawLockPreview(Canvas c, Object root) {
        // Caller has positively identified the idle state. During a lock
        // transition the two native lock fields may briefly disagree.
        // Render the locked layout conservatively until both agree.
        // Keep the live clock and date visible while the exterior keys are locked.
        if(lockedAlerts && lockedAlertAllowed(root)){drawLockedAlertPanel(c);return;}
        lockedAlerts=false;
        boolean immersive=drawLockedMusic(c,root);
        if(!immersive) drawClock(c);
        int saved = c.save();
        try {
            c.scale(c.getWidth() / 128f, c.getHeight() / 140f);
            c.clipRect(0, 0, 128, 140);
            if(horizonUI){horizon.lockFooter(c,immersive);return;}
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(immersive?Color.WHITE:themeInk());
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(1.5f);
            c.drawRoundRect(113, 3, 121, 12, 4, 4, p);
            p.setStyle(Paint.Style.FILL);
            c.drawRoundRect(110, 9, 124, 20, 2, 2, p);
            p.setColor(themeBg());
            c.drawCircle(117, 13, 1.4f, p);
            c.drawRect(116, 13, 118, 17, p);
            // Layout preview: native unlock remains in charge.
            p.setColor(themeBg());
            c.drawRect(0, 120, 128, 140, p);
            p.setColor(themeSurface());
            c.drawLine(4, 120, 124, 120, p);
            p.setColor(softkeyInk());
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(11);
            boolean combo=twoKeyUnlock();
            long start = combo?-1L:rightHoldStart;
            long elapsed = start < 0 ? 0 : SystemClock.uptimeMillis() - start;
            // Expire a stale press if native firmware never delivers release.
            if (elapsed > 10000 || nativeUnlockDone) { start = -1L; }
            if (start >= 0) {
                int remaining = (int) Math.max(0, (UNLOCK_HOLD_MS - elapsed + 999) / 1000);
                c.drawText(remaining > 0 ? remaining + "s" : "Release", 5, 134, p);
            }
            if(start<0 && lockedAlertAllowed(root) && orbitListener!=null) c.drawText("Alerts",5,134,p);
            p.setTextAlign(Paint.Align.RIGHT);
            p.setTextSize(11);c.drawText("Unlock", 123, 134, p);
        } finally { c.restoreToCount(saved); }
    }

    // Refresh immediately after the native main-thread lock-state event commits.
    // No native lock fields are modified and no synthetic keys are sent.
    private int lockRedrawGeneration;
    private boolean lockRedrawPending;

    private void queueLockRedraw(Object content) {
        if (liveHandler == null || content == null || twoKeyUnlock()) return;
        liveHandler.post(() -> {
            final int generation = ++lockRedrawGeneration;
            lockRedrawPending = true;
            for (long delay : new long[]{0L, 32L, 80L, 160L, 320L, 640L, 1200L, 2200L, 3200L}) {
                liveHandler.postDelayed(() -> {
                    if (generation != lockRedrawGeneration || !lockRedrawPending) return;
                    try {
                        Object root = navRoot;
                        if (root != null && (contentField.get(root) != content
                                || !displayOnField.getBoolean(root))) {
                            lockRedrawPending = false;
                            return;
                        }
                        // The native confirmation state can still be on top.
                        // Wait for idle rather than painting over another native screen.
                        if (root != null && ((canTick() && navigationAllowedFor(root)) || visualUnlockAllowed(root))) {
                            refreshUnlockedFrame("callback");
                        } else if (root != null && screenIdField.getInt(root) == 1
                                && !contentLockField.getBoolean(content)
                                && !unlockHintField.getBoolean(content)) {
                            requestNativeIdleRefresh(content);
                        }
                    } catch (Throwable t) { Log.w(TAG, "LOCKFAST retry failed", t); }
                    if (delay == 3200L && generation == lockRedrawGeneration)
                        lockRedrawPending = false;
                }, delay);
            }
        });
    }

    private void requestNativeIdleRefresh(Object content) throws Exception {
        Field on = content.getClass().getDeclaredField("mIsExternalDisplayScreenOnOff");
        on.setAccessible(true);
        if (!on.getBoolean(content)) return;
        Method refresh = content.getClass().getDeclaredMethod(
            "enqueMsgForHandler", int.class, android.os.Bundle.class);
        refresh.setAccessible(true);
        refresh.invoke(content, 1, new android.os.Bundle());
    }

    private void refreshUnlockedFrame(String reason) {
        if (!lockRedrawPending || syntheticUpdate || twoKeyUnlock()) return;
        if (canTick() && navigationAllowedFor(liveRoot)) {
            lockRedrawPending = false;
            rightHoldStart = -1L;
            redrawPopupFrame();
            scheduleLive();
            Log.i(TAG, "LOCKFAST unlocked idle frame submitted: " + reason);
            return;
        }
        Object root = navRoot;
        if (!visualUnlockAllowed(root)) return;
        try {
            Bitmap next = liveRoot == root && liveFrame != null
                    ? liveFrame.copy(Bitmap.Config.ARGB_8888, true)
                    : Bitmap.createBitmap(128, 140, Bitmap.Config.ARGB_8888);
            if (next == null) return;
            drawUnlockedHome(new Canvas(next));
            syntheticUpdate = true;
            updateMethod.invoke(root, next, 1);
            lockRedrawPending = false;
            rightHoldStart = -1L;
            liveRoot = root;
            liveFrame = next.copy(Bitmap.Config.ARGB_8888, true);
            idleScreenId = 1;
            scheduleLive();
            Log.i(TAG, "LOCKFAST unlocked transition frame submitted: " + reason);
        } catch (Throwable t) { Log.w(TAG, "LOCKFAST transition redraw failed", t); }
        finally { syntheticUpdate = false; }
    }

    private void installLockCommitRefresh(ClassLoader loader) {
        try {
            Class<?> handler = Class.forName(
                "com.android.systemui.externaldisplay.ContentView$TimeoutHandler", false, loader);
            XposedBridge.hookAllMethods(handler, "handleMessage", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || param.args.length == 0
                            || !(param.args[0] instanceof android.os.Message)) return;
                    android.os.Message m = (android.os.Message) param.args[0];
                    if (m.what != 100 || (m.arg1 != 43 && m.arg1 != 53)) return;
                    if (!lockRedrawPending) return;
                    final int event = m.arg1;
                    liveHandler.post(() -> refreshUnlockedFrame("native event " + event));
                }
            });
            Log.i(TAG, "LOCKFAST native event observer installed");
        } catch (Throwable t) { Log.w(TAG, "LOCKFAST native event observer unavailable", t); }
    }

    private void installLockProbe(ClassLoader loader) {
        try {
            for (String name : new String[]{"ContentView", "IdleState", "RootView$1"}) {
                Class<?> cls;
                try { cls=Class.forName("com.android.systemui.externaldisplay." + name, false, loader); }
                catch(Throwable t) { Log.w(TAG,"LOCKPROBE class unavailable: "+name,t); continue; }
                for (Method m : cls.getDeclaredMethods()) {
                    String method = m.getName();
                    if (name.equals("RootView$1")) Log.i(TAG, "LOCKPROBE callback " + m.toGenericString());
                    if (!(method.equals("softKeyClicked") || method.equals("notifyUnlockHint")
                            || method.equals("notifyUnlockDismiss") || method.equals("notifyExtLockState")
                            || (name.equals("RootView$1") && method.toLowerCase(Locale.US).matches(".*(key|lock|screen|display).*")))) continue;
                    if (java.lang.reflect.Modifier.isAbstract(m.getModifiers())) continue;
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (param.hasThrowable() || !name.equals("ContentView")) return;
                            if ((method.equals("notifyUnlockDismiss") && param.args.length >= 1
                                    && Boolean.TRUE.equals(param.args[0]))
                                    || (method.equals("notifyExtLockState") && param.args.length >= 2
                                    && Integer.valueOf(0).equals(param.args[0])
                                    && Boolean.FALSE.equals(param.args[1]))) {
                                if (method.equals("notifyExtLockState")) {
                                    unlockConfirmedContent = param.thisObject;
                                    unlockConfirmedUntil = SystemClock.uptimeMillis() + 4000L;
                                }
                                queueLockRedraw(param.thisObject);
                            } else if (method.equals("notifyExtLockState") && param.args.length >= 2
                                    && Integer.valueOf(0).equals(param.args[0])
                                    && Boolean.TRUE.equals(param.args[1]) && liveHandler != null) {
                                nativeUnlockDone = false;
                                nativeTwoKeyHint = null;
                                unlockConfirmedUntil = 0L;
                                unlockConfirmedContent = null;
                                liveHandler.post(() -> { ++lockRedrawGeneration; lockRedrawPending = false; });
                            }
                        }
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (name.equals("ContentView") && method.equals("notifyUnlockHint")
                                        && param.args.length >= 2) {
                                    Object phase = param.args[0];
                                    Object done = param.args[param.args.length - 1];
                                    if (phase instanceof Integer && done instanceof Boolean)
                                        observeNativeUnlockHint(param.thisObject,(Integer) phase, (Boolean) done);
                                    else once("lockui1007:callback:"+param.method.toString(),
                                        "LOCKUI1007 unrecognized callback signature="+param.method.toString());
                                } else if (name.equals("ContentView") && method.equals("notifyUnlockDismiss")) {
                                    rightHoldStart = -1L;
                                    nativeUnlockDone = false;
                                    nativeTwoKeyHint = null;
                                    if(!twoKeyUnlock(param.thisObject)) requestHoldFrame();
                                }
                                StringBuilder msg = new StringBuilder("LOCKPROBE " + name + "." + method);
                                for (Object arg : param.args) {
                                    if (arg instanceof android.view.KeyEvent) {
                                        android.view.KeyEvent e = (android.view.KeyEvent) arg;
                                        msg.append(" key=").append(e.getKeyCode()).append(" action=").append(e.getAction()).append(" heldMs=").append(e.getEventTime()-e.getDownTime());
                                        if (!lockedAlerts && (e.getKeyCode() == 324 || e.getScanCode() == 60)) {
                                            observeRightHold(e);
                                        }
                                    } else if (arg instanceof Integer || arg instanceof Boolean) msg.append(" arg=").append(arg);
                                }
                                msg.append(" locked=").append(lockPreviewAllowed(navRoot));
                                Log.i(TAG, msg.toString());
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            }
            Log.i(TAG, "LOCKPROBE v0.7.2.2 right hold layout preview installed");
        } catch (Throwable t) { Log.w(TAG, "LOCKPROBE setup failed", t); }
    }

    // Popup state is confined to the main looper. No message text is retained.
    private long popupUntil;
    private long popupLength = 5000L;
    private volatile Object notificationRoot;
    private int notificationSelection;
    private volatile boolean notificationPopups = true, notificationWake = true,
            notificationIcons = true, notificationCount = true, notificationProgress = true;
    private volatile int notificationDuration = 5, notificationPrivacy = 1;
    private final String[] notificationOptions = {"Show popups", "Popup duration", "Wake display", "Show app icons", "Show count", "Notification privacy", "Popup timer"};
    private final int[] notificationDurations = {3,5,10,15};
    private long wakeGeneration;
    private long lastWakeRequest;
    private boolean notificationPolicyAllows(Object root) {
        try {
            Context ctx = (Context) hudField(root,"mContext");
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && ((!km.isDeviceLocked() && !km.isKeyguardLocked()) ||
                android.provider.Settings.Secure.getInt(ctx.getContentResolver(),"lock_screen_show_notifications",0)==1);
        } catch(Throwable t) { return false; }
    }
    private void requestNotificationWake(StatusBarNotification sbn, boolean identityOnLock) {
        try {
            Object root = notificationRoot;
            if (!notificationWake || root == null || !notificationPolicyAllows(root)
                    || screenIdField.getInt(root) != 1 || displayOnField.getBoolean(root)) return;
            Context ctx = (Context) hudField(root,"mContext");
            android.os.PowerManager power = ctx.getSystemService(android.os.PowerManager.class);
            if (power == null || power.isInteractive()) return;
            long now = SystemClock.uptimeMillis();
            if (lastWakeRequest != 0 && now-lastWakeRequest < 3000L) return;
            lastWakeRequest = now;
            Object ext = hudField(root,"mExternalDisplay");
            Method wake = ext.getClass().getMethod("setDisplayState",int.class);
            Object result = wake.invoke(ext,1);
            Log.i(TAG,"POPUP native wake requested result="+result);
            if (!Boolean.TRUE.equals(result)) return;
            long generation = ++wakeGeneration;
            awaitNotificationWake(sbn,identityOnLock,generation,now+2500L);
        } catch(Throwable t) { Log.w(TAG,"POPUP native wake unavailable",t); }
    }
    private void awaitNotificationWake(StatusBarNotification sbn, boolean identityOnLock,long generation,long deadline) {
        liveHandler.postDelayed(() -> {
            if (generation != wakeGeneration || !notificationPopups || !notificationWake
                    || !activeAlerts.containsKey(sbn.getKey())) return;
            if (canTick() && popupStateAllowed(liveRoot)) { startPopup(sbn,identityOnLock); return; }
            try { if (notificationRoot == null || screenIdField.getInt(notificationRoot)!=1) return; }
            catch(Throwable t) { return; }
            if (SystemClock.uptimeMillis()<deadline) awaitNotificationWake(sbn,identityOnLock,generation,deadline);
            else Log.i(TAG,"POPUP native wake timed out awaiting idle frame");
        },100L);
    }
    private String popupPackage;
    private boolean popupIdentityOnLock;
    private String lastPopupKey;
    private long lastPopupAt;
    private Object popupRoot;

    private boolean eligibleNotification(StatusBarNotification sbn,
            NotificationListenerService.RankingMap map) {
        Notification n = sbn.getNotification();
        if (n == null || sbn.isOngoing() || !sbn.isClearable()) return false;
        if ((n.flags & (Notification.FLAG_GROUP_SUMMARY | Notification.FLAG_FOREGROUND_SERVICE)) != 0)
            return false;
        if (Notification.CATEGORY_CALL.equals(n.category) || Notification.CATEGORY_ALARM.equals(n.category)
                || Notification.CATEGORY_SERVICE.equals(n.category)) return false;
        String pkg = sbn.getPackageName();
        if ("android".equals(pkg) || "com.android.systemui".equals(pkg)) return false;
        if (!android.os.Process.myUserHandle().equals(sbn.getUser())) return false;
        // Silent and low-importance messages belong in the list, not necessarily a popup.
        NotificationListenerService.Ranking ranking = new NotificationListenerService.Ranking();
        return map == null || !map.getRanking(sbn.getKey(), ranking) || ranking.getImportance() > 0;
    }

    private void startPopup(StatusBarNotification sbn, boolean identityOnLock) {
        try {
            loadCoverPreferences();
            if (!notificationPopups || !notificationPolicyAllows(notificationRoot)) return;
            long now = SystemClock.uptimeMillis();
            if (sbn.getKey().equals(lastPopupKey) && now - lastPopupAt < 5000L) return;
            if (!canTick() || !popupStateAllowed(liveRoot)) {
                requestNotificationWake(sbn,identityOnLock);
                return;
            }
            lastPopupKey = sbn.getKey(); lastPopupAt = now;
            popupIdentityOnLock = identityOnLock;
            popupLength = notificationDuration * 1000L;
            popupPackage = sbn.getPackageName(); popupRoot = liveRoot; popupUntil = now + popupLength;
            liveHandler.removeCallbacks(popupExpiry);
            liveHandler.postDelayed(popupExpiry, popupLength);
            scheduleLive();
            Log.i(TAG, "POPUP show");
            redrawPopupFrame();
        } catch (Throwable t) { clearPopup(); Log.w(TAG, "POPUP failed", t); }
    }

    private boolean popupStateAllowed(Object root) {
        try {
            if (!navigationReady || root == null || !displayOnField.getBoolean(root)
                    || screenIdField.getInt(root) != 1) return false;
            Object content = contentField.get(root);
            return content != null && !unlockHintField.getBoolean(content);
        } catch (Throwable t) { return false; }
    }

    private boolean popupVisibleFor(Object root) {
        return popupUntil > SystemClock.uptimeMillis() && popupRoot == root
            && popupStateAllowed(root);
    }

    private void clearPopup() {
        popupUntil = 0; popupRoot = null; popupPackage = null; popupIdentityOnLock = false;
        if (liveHandler != null) liveHandler.removeCallbacks(popupExpiry);
    }

    private final Runnable popupExpiry = () -> {
        clearPopup();
        Log.i(TAG, "POPUP expired");
        redrawPopupFrame();
    };

    private void redrawPopupFrame() {
        if (!canTick() || syntheticUpdate) return;
        try {
            Bitmap next = liveFrame.copy(Bitmap.Config.ARGB_8888, true);
            if (next == null) return;
            Canvas c = new Canvas(next);
            if (navigationAllowed()) drawNavigationFrame(c); else { menuPage = 0; clearCallbackConfirmation(); drawClock(c); drawLockPreview(c, liveRoot); }
            drawPopup(c, liveRoot);
            syntheticUpdate = true;
            updateMethod.invoke(liveRoot, next, 1);
        } catch (Throwable t) { Log.w(TAG, "POPUP redraw failed", t); }
        finally { syntheticUpdate = false; }
    }

    private void drawPopup(Canvas c, Object root) {
        if (!popupVisibleFor(root)) return;
        int saved = c.save();
        try {
            c.clipRect(0, 0, 128, 120); // Never erase native lock/softkey labels.
            c.drawColor(themeBg());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            String label = "Notification";
            Drawable icon = null;
            // Identify the app if the device permits lock-screen notifications.
            if (notificationPrivacy != 0) {
                try {
                    Context ctx = (Context) hudField(root,"mContext");
                    if (identityAllowed(ctx, popupIdentityOnLock)) {
                        android.content.pm.PackageManager pm = ctx.getPackageManager();
                        label = pm.getApplicationLabel(pm.getApplicationInfo(popupPackage, 0)).toString();
                        if (notificationIcons) icon = pm.getApplicationIcon(popupPackage);
                    }
                } catch (Throwable ignored) { label = "Notification"; icon = null; }
            }
            if(horizonUI){horizon.popup(c,label,icon);return;}
            if (icon != null) {
                if(horizonUI)icon.setBounds(49,16,79,46);else icon.setBounds(43, 8, 85, 50); icon.draw(c);
            } else if(horizonUI){
                int sv=c.save();c.translate(64,31);c.scale(2.5f,2.5f);p.setColor(accentColor());drawMenuGlyph(c,p,2,0,0);c.restoreToCount(sv);
            } else {
                p.setColor(themeInk()); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2);
                c.drawRoundRect(43, 13, 85, 44, 5, 5, p);
                c.drawLine(43, 15, 64, 31, p); c.drawLine(85, 15, 64, 31, p);
            }
            p.setStyle(Paint.Style.FILL); p.setColor(themeInk()); p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(horizonUI?15:14);
            while (label.length() > 1 && p.measureText(label) > 116) label = label.substring(0, label.length()-1);
            c.drawText(label, 64, 70, p);
            p.setTypeface(Typeface.DEFAULT); p.setTextSize(horizonUI?10:12);if(horizonUI)p.setColor(themeMuted());
            c.drawText("New notification", 64, 88, p);
            if (notificationProgress) {
                p.setColor(themeSurface()); c.drawRect(12, 105, 116, horizonUI?107:109, p);
                p.setColor(accentColor());
                float fraction = Math.max(0f, Math.min(1f, (popupUntil-SystemClock.uptimeMillis())/(float)popupLength));
                c.drawRect(12, 105, 12 + 104*fraction, horizonUI?107:109, p);
            }
        } finally { c.restoreToCount(saved); }
    }

    // Live refresh uses the native content update path; notification wake is separate.
    private Handler liveHandler;
    private Field displayOnField, screenIdField;
    private Method updateMethod, idleIdMethod;
    private Object liveRoot;
    private volatile Object navRoot;
    private Bitmap liveFrame;
    private int idleScreenId;
    private boolean liveReady, tickQueued;
    private volatile boolean syntheticUpdate;
    private final ThreadLocal<IdleDraw> pendingIdle = new ThreadLocal<>();

    private static final class IdleDraw {
        final int id;
        final long when;
        IdleDraw(int id) { this.id = id; when = SystemClock.uptimeMillis(); }
    }

    private void noteIdleDraw(Object idle) {
        if (!liveReady || Looper.myLooper() != Looper.getMainLooper()) return;
        try {
            pendingUnlockDraw.remove();
            pendingIdle.set(new IdleDraw((Integer) idleIdMethod.invoke(idle)));
        } catch (Throwable t) { pendingIdle.remove(); }
    }

    private void installLiveClock(ClassLoader loader) {
        try {
            Class<?> root = Class.forName(
                "com.android.systemui.externaldisplay.RootView", false, loader);
            Class<?> idle = Class.forName(
                "com.android.systemui.externaldisplay.IdleState", false, loader);
            displayOnField = root.getDeclaredField("mIsExtDisplayOn");
            screenIdField = root.getDeclaredField("mScreenId");
            displayOnField.setAccessible(true);
            screenIdField.setAccessible(true);
            idleIdMethod = idle.getDeclaredMethod("getScreenId");
            idleIdMethod.setAccessible(true);
            updateMethod = root.getDeclaredMethod("updateDisplay", Bitmap.class, int.class);
            updateMethod.setAccessible(true);
            liveHandler = new Handler(Looper.getMainLooper());
            XposedBridge.hookAllConstructors(root,new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) { notificationRoot = param.thisObject; }
            });

            XposedBridge.hookMethod(updateMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    notificationRoot = param.thisObject;
                    if(localTimeoutReady && !syntheticUpdate) {
                        final Object observed=param.thisObject;
                        liveHandler.post(() -> {
                            try { if(localTimeoutRoot!=observed && observed==notificationRoot && displayOnField.getBoolean(observed)) localDisplayEvent(observed,true); }
                            catch(Throwable ignored) {}
                        });
                    }
                    if (Looper.myLooper() != Looper.getMainLooper()
                            || syntheticUpdate || !Integer.valueOf(1).equals(param.args[1])) return;
                    // Every native content update invalidates the old frame first.
                    IdleDraw mark = pendingIdle.get();
                    pendingIdle.remove();
                    Long hintDraw = pendingUnlockDraw.get();
                    pendingUnlockDraw.remove();
                    boolean isHint = hintDraw != null && SystemClock.uptimeMillis() - hintDraw <= 250;
                    // Keep the last idle bitmap only across a positively identified hint frame.
                    stopLive(!isHint || liveRoot != param.thisObject);
                    if (hintDraw != null && SystemClock.uptimeMillis() - hintDraw <= 250
                            && param.args[0] instanceof Bitmap) {
                        if (twoKeyUnlock()) {
                            // The last-priority frame hook owns two-key rendering.
                            stopLive(true);
                            menuPage=0; clearCallbackConfirmation(); clearPopup();
                            param.setObjectExtra("x320.twoKey.mark",Boolean.TRUE);
                            return;
                        }
                        Bitmap b = (Bitmap) param.args[0];
                        if (b.getWidth() == 128 && b.getHeight() == 140) {
                            try {
                                Bitmap themed = b.copy(Bitmap.Config.ARGB_8888, true);
                                if (themed != null) {
                                    drawUnlockConfirmation(new Canvas(themed));
                                    param.args[0] = themed;
                                    once("lockui:hint", "LOCKUI themed native confirmation");
                                }
                            } catch (Throwable t) { Log.w(TAG, "LOCKUI confirmation draw failed", t); }
                        }
                        menuPage = 0; clearCallbackConfirmation(); clearPopup();
                        return;
                    }
                    if (mark != null && SystemClock.uptimeMillis() - mark.when <= 250) {
                        param.setObjectExtra("x320.live.idle", mark);
                        navRoot = param.thisObject;
                        if (param.args[0] instanceof Bitmap) {
                            Bitmap original = (Bitmap) param.args[0];
                            if (original.getWidth() == 128 && original.getHeight() == 140) {
                                try {
                                    Bitmap themed = original.copy(Bitmap.Config.ARGB_8888, true);
                                    if (themed != null) {
                                        param.setObjectExtra("x320.nav.original", original);
                                        Canvas themedCanvas = new Canvas(themed);
                                        if (navigationAllowedFor(navRoot)) drawNavigationFrame(themedCanvas);
                                        else if (visualUnlockAllowed(navRoot)) drawUnlockedHome(themedCanvas);
                                        else { menuPage = 0; clearCallbackConfirmation(); drawLockPreview(themedCanvas, navRoot); }
                                        once("lockui:final-idle", "LOCKUI final idle bitmap themed");
                                        drawPopup(themedCanvas, navRoot);
                                        param.args[0] = themed;
                                    }
                                } catch (Throwable t) { Log.w(TAG, "NAV native frame failed", t); }
                            }
                        } else { menuPage = 0; clearCallbackConfirmation(); }
                    } else { lockedAlerts=false; alertDetail=false; alertActionKey=null; menuPage = 0; clearCallbackConfirmation(); navRoot = null; unlockConfirmedUntil = 0L; unlockConfirmedContent = null; clearPopup(); }
                }
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Looper.myLooper() != Looper.getMainLooper() || syntheticUpdate
                            || param.hasThrowable() || !Integer.valueOf(1).equals(param.args[1])) return;
                    try {
                        IdleDraw mark = (IdleDraw) param.getObjectExtra("x320.live.idle");
                        if (mark == null || !(param.args[0] instanceof Bitmap)) {
                            menuPage = 0; clearCallbackConfirmation();
                            if (param.thisObject == liveRoot) scheduleLive();
                            return;
                        }
                        Bitmap b = (Bitmap) param.args[0];
                        Object original = param.getObjectExtra("x320.nav.original");
                        if (original instanceof Bitmap) b = (Bitmap) original;
                        if (b.getWidth() != 128 || b.getHeight() != 140) return;
                        int actual = screenIdField.getInt(param.thisObject);
                        if (actual != mark.id) {
                            clearPopup();
                            once("live:mismatch:" + actual + ":" + mark.id,
                                "LIVE screen id mismatch root=" + actual + " idle=" + mark.id);
                            return;
                        }
                        liveFrame = b.copy(Bitmap.Config.ARGB_8888, true);
                        if (liveFrame == null) return;
                        liveRoot = param.thisObject;
                        idleScreenId = mark.id;
                        scheduleLive();
                        if(themeHudPending && liveHandler!=null){liveHandler.removeCallbacks(themeHudRetry);liveHandler.postDelayed(themeHudRetry,100L);}
                        if (lockRedrawPending && navigationAllowedFor(liveRoot))
                            liveHandler.post(() -> refreshUnlockedFrame("idle bitmap committed"));
                    } catch (Throwable t) { stopLive(true); Log.w(TAG, "LIVE capture failed", t); }
                }
            });

            // A native write can be the first event after a screen wake.
            XposedBridge.hookAllMethods(root, "writeToDisplay", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Looper.myLooper() == Looper.getMainLooper() && !syntheticUpdate
                            && param.thisObject == liveRoot) scheduleLive();
                }
            });
            liveReady = true;
            Log.i(TAG, "LIVE hooks installed");
        } catch (Throwable t) { Log.w(TAG, "LIVE setup failed; stock refresh retained", t); }
    }

    private void once(String key, String message) {
        synchronized (seen) { if (seen.add(key)) Log.i(TAG, message); }
    }

    private boolean canTick() {
        try {
            return liveReady && liveRoot != null && liveFrame != null
                && !(twoKeyUnlock() && contentField != null && unlockHintField != null
                    && contentField.get(liveRoot) != null && unlockHintField.getBoolean(contentField.get(liveRoot)))
                && displayOnField.getBoolean(liveRoot)
                && (screenIdField.getInt(liveRoot) == idleScreenId
                    || (screenIdField.getInt(liveRoot) == 3 && visualUnlockAllowed(liveRoot)));
        } catch (Throwable t) { return false; }
    }

    private void scheduleLive() {
        if (!canTick() || tickQueued) return;
        tickQueued = true;
        liveHandler.postDelayed(liveTick, rightHoldStart >= 0 && !nativeUnlockDone
                && SystemClock.uptimeMillis() - rightHoldStart <= 10000L
                ? 150L : 1000L - System.currentTimeMillis() % 1000L);
        once("live:armed", "LIVE timer armed");
    }

    private void stopLive(boolean discard) {
        if (liveHandler != null) liveHandler.removeCallbacks(liveTick);
        tickQueued = false;
        if (discard) { liveRoot = null; liveFrame = null; }
    }

    private final Runnable liveTick = new Runnable() {
        @Override public void run() {
            tickQueued = false;
            if (!canTick()) {
                // The native renderer may be between frames during a hold.
                // Release, native completion or the expiry guard clears it.
                lockedAlerts=false; alertDetail=false; alertActionKey=null;
                once("live:paused", "LIVE timer paused (screen off or not idle)");
                menuPage = 0; clearCallbackConfirmation();
                clearPopup();
                stopLive(false);
                return;
            }
            try {
                // Static pages still check lock/overlay state each tick, but allocate no frame.
                if (menuPage != 0 && menuPage != 2 && menuPage != 3 && menuPage != 4 && menuPage != 5 && menuPage != 7 && menuPage != 8 && !(menuPage == 6 && settingsSection == 1 && facePreview) && navigationAllowed() && !popupVisibleFor(liveRoot) && popupUntil == 0) { scheduleLive(); return; }
                // Keep native softkeys and avoid sharing mutable submitted bitmaps.
                Bitmap next = liveFrame.copy(Bitmap.Config.ARGB_8888, true);
                if (next == null) throw new IllegalStateException("bitmap copy failed");
                Canvas frameCanvas = new Canvas(next);
                if (visualUnlockAllowed(liveRoot) && !navigationAllowedFor(liveRoot)) {
                    menuPage = 0; clearCallbackConfirmation();
                    drawUnlockedHome(frameCanvas);
                } else if (!navigationAllowed()) {
                    menuPage = 0; clearCallbackConfirmation();
                    // The cached frame is the unmodified native idle bitmap.
                    drawClock(frameCanvas);
                    drawLockPreview(frameCanvas, liveRoot);
                } else {
                    drawNavigationFrame(new Canvas(next));
                }
                drawPopup(new Canvas(next), liveRoot);
                syntheticUpdate = true;
                updateMethod.invoke(liveRoot, next, 1);
                once("live:tick", "LIVE first clock tick submitted");
            } catch (Throwable t) {
                stopLive(true);
                Log.w(TAG, "LIVE refresh disabled after error", t);
                return;
            } finally { syntheticUpdate = false; }
            scheduleLive();
        }
    };

    // Navigation is limited to an illuminated, unlocked native idle state.
    private volatile boolean navigationReady;
    private Field lockField, contentField, unlockHintField, contentLockField;
    // Main-looper only: retain metadata, not notification contents or senders.
    private static final int MAX_ALERTS = 50;
    private static final class CoverAlert {
        final String pkg, key;
        final long posted;
        final boolean identityOnLock;
        final int visibility;
        final StatusBarNotification sbn;
        CoverAlert(StatusBarNotification sbn, boolean identityOnLock,int visibility) {
            this.sbn=sbn; this.key=sbn.getKey(); this.pkg=sbn.getPackageName(); this.posted=sbn.getPostTime(); this.identityOnLock=identityOnLock; this.visibility=visibility;
        }
    }
    private final java.util.LinkedHashMap<String, CoverAlert> activeAlerts = new java.util.LinkedHashMap<>();
    private int alertSelection, alertTextPage;
    private boolean alertDetail, alertDismissMenu;
    private int lockVisibility(StatusBarNotification sbn,NotificationListenerService.RankingMap map) {
        try {
            NotificationListenerService.Ranking r=new NotificationListenerService.Ranking();
            if(map==null||!map.getRanking(sbn.getKey(),r))return Notification.VISIBILITY_SECRET;
            int override=((Number)r.getClass().getMethod("getLockscreenVisibilityOverride").invoke(r)).intValue();
            return override==-1000?sbn.getNotification().visibility:Math.min(override,sbn.getNotification().visibility);
        }catch(Throwable ignored){return Notification.VISIBILITY_SECRET;}
    }
    private void rememberAlert(StatusBarNotification sbn, boolean identityOnLock,int visibility) {
        String key=sbn.getKey(); boolean existed=activeAlerts.containsKey(key);
        activeAlerts.remove(key);
        activeAlerts.put(key,new CoverAlert(sbn,identityOnLock,visibility));
        while(activeAlerts.size()>MAX_ALERTS)activeAlerts.remove(activeAlerts.keySet().iterator().next());
        if(!alertDetail&&!existed)alertSelection=0;
    }

    private void forgetAlert(String key) {
        if (activeAlerts.remove(key) == null) return;
        alertSelection = Math.min(alertSelection, Math.max(0, activeAlerts.size()-1));
        if(key.equals(alertActionKey)){alertDetail=false;alertActionKey=null;}
        Log.i(TAG, "ALERTS active=" + activeAlerts.size());
    }

    // App identity only. Never retain message text or identify secret alerts
    // on a locked device. Keep other user/profile notifications generic.
    private boolean lockIdentityEligible(StatusBarNotification sbn,
            NotificationListenerService.RankingMap map) {
        try {
            if (sbn.getNotification().visibility == Notification.VISIBILITY_SECRET
                    || !android.os.Process.myUserHandle().equals(sbn.getUser())) return false;
            NotificationListenerService.Ranking r = new NotificationListenerService.Ranking();
            if (map == null || !map.getRanking(sbn.getKey(), r)) return false;
            // Sonim's SystemUI can access the framework ranking visibility override.
            Method m = r.getClass().getMethod("getLockscreenVisibilityOverride");
            if (((Number) m.invoke(r)).intValue() == Notification.VISIBILITY_SECRET) return false;
            return true;
        } catch (Throwable ignored) { return false; }
    }

    private boolean identityAllowed(Context ctx, boolean identityOnLock) {
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            if (km == null) return false;
            if (!km.isDeviceLocked() && !km.isKeyguardLocked()) return true;
            return identityOnLock && android.provider.Settings.Secure.getInt(
                    ctx.getContentResolver(), "lock_screen_show_notifications", 0) == 1;
        } catch (Throwable ignored) { return false; }
    }

    private boolean alertNamesAllowed() {
        try {
            if (!navigationAllowed()) return false;
            Context ctx = (Context) hudField(navRoot, "mContext");
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && !km.isDeviceLocked() && !km.isKeyguardLocked();
        } catch (Throwable ignored) { return false; }
    }

    // Alerts may be browsed on the unlocked cover when Android permits them.
    // App identity is separately checked; timestamps remain device-unlocked only.
    private boolean alertListAllowed() {
        try {
            if (!navigationAllowed() && !(lockedAlerts && lockedAlertAllowed(navRoot))) return false;
            return notificationPolicyAllows(navRoot);
        } catch (Throwable ignored) { return false; }
    }

    private String alertLabel(CoverAlert a) {
        if (!alertIdentityVisible(a)) return "Notification";
        try {
            Context ctx = (Context) hudField(navRoot, "mContext");
            if (!identityAllowed(ctx, a.identityOnLock)) return "Notification";
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(a.pkg, 0)).toString();
        } catch (Throwable ignored) { return "Notification"; }
    }

    private boolean alertIdentityVisible(CoverAlert a) {
        try {return notificationPrivacy!=0 && alertListAllowed() && android.os.Process.myUserHandle().equals(a.sbn.getUser()) && identityAllowed((Context)hudField(navRoot,"mContext"),a.identityOnLock);}catch(Throwable ignored){return false;}
    }
    private Notification alertContent(CoverAlert a) {
        if(notificationPrivacy!=2||!alertIdentityVisible(a))return null;
        try {
            Context ctx=(Context)hudField(navRoot,"mContext");
            KeyguardManager km=(KeyguardManager)ctx.getSystemService(Context.KEYGUARD_SERVICE);
            if(km==null)return null;
            Notification n=a.sbn.getNotification();
            if(!km.isDeviceLocked()&&!km.isKeyguardLocked())return n;
            if(a.visibility==Notification.VISIBILITY_SECRET)return null;
            if(a.visibility==Notification.VISIBILITY_PUBLIC||android.provider.Settings.Secure.getInt(ctx.getContentResolver(),"lock_screen_allow_private_notifications",0)==1)return n;
            return n.publicVersion;
        }catch(Throwable ignored){return null;}
    }
    private String extraText(Notification n,String key) {
        try {CharSequence cs=n.extras.getCharSequence(key);if(cs!=null)return cs.toString().trim();}catch(Throwable ignored){}return "";
    }
    private String alertSummary(CoverAlert a) {
        Notification n=alertContent(a);if(n==null)return "Notification";
        String t=extraText(n,Notification.EXTRA_TITLE);if(t.isEmpty())t=extraText(n,Notification.EXTRA_TEXT);return t.isEmpty()?"Notification":t;
    }
    private String withoutSenderPrefix(String sender,String body) {
        if(body==null)return "";
        body=body.trim();
        if(sender==null||sender.trim().isEmpty())return body;
        for(String prefix:new String[]{sender.trim()+":",sender.trim()+" :"})
            if(body.regionMatches(true,0,prefix,0,prefix.length()))return body.substring(prefix.length()).trim();
        return body;
    }
    private java.util.ArrayList<String> alertLines(CoverAlert a) {
        java.util.ArrayList<String> lines=new java.util.ArrayList<>(); Notification n=alertContent(a);
        StringBuilder text=new StringBuilder();
        if(n==null)text.append(notificationPrivacy==2?"Details hidden by Android privacy settings":"Enable Details in Notification privacy.");
        else {
            String title=extraText(n,Notification.EXTRA_TITLE);
            String previousSender=title;
            for(String key:new String[]{Notification.EXTRA_TITLE,Notification.EXTRA_SUB_TEXT,Notification.EXTRA_SUMMARY_TEXT}){String value=extraText(n,key);if(!value.isEmpty()&&text.indexOf(value)<0)text.append(value).append('\n');}
            boolean messages=false;
            try {android.os.Parcelable[] raw=n.extras.getParcelableArray(Notification.EXTRA_MESSAGES);if(raw!=null){for(Notification.MessagingStyle.Message m:Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw)){android.app.Person person=m.getSenderPerson();CharSequence sender=person==null?m.getSender():person.getName();String senderName=sender==null?"":sender.toString().trim();String body=m.getText()==null?"":m.getText().toString().trim();if(!senderName.isEmpty()&&!senderName.equalsIgnoreCase(previousSender)){text.append(senderName).append('\n');previousSender=senderName;}if(!body.isEmpty())text.append(withoutSenderPrefix(senderName.isEmpty()?previousSender:senderName,body));text.append('\n');messages=true;if(text.length()>3500)break;}}}catch(Throwable ignored){}
            if(!messages){String body=extraText(n,Notification.EXTRA_BIG_TEXT);if(body.isEmpty())body=extraText(n,Notification.EXTRA_TEXT);body=withoutSenderPrefix(title,body);if(!body.isEmpty()&&text.indexOf(body)<0)text.append(body).append('\n');try{CharSequence[] items=n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);if(items!=null)for(CharSequence item:items)if(item!=null){String line=withoutSenderPrefix(title,item.toString());if(!line.isEmpty()&&text.indexOf(line)<0)text.append(line).append('\n');}}catch(Throwable ignored){}}
            if(text.length()==0)text.append("No text supplied by app");
        }
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);p.setTextSize(10);p.setTypeface(Typeface.DEFAULT);
        String raw=text.substring(0,Math.min(4000,text.length()));
        for(String line:raw.split("\\n")){String rest=line.trim();while(!rest.isEmpty()&&lines.size()<160){int count=Math.max(1,p.breakText(rest,true,116,null));if(count<rest.length()){int space=rest.lastIndexOf(' ',count-1);if(space>0)count=space;}lines.add(rest.substring(0,count));rest=rest.substring(count).trim();}}
        if(lines.isEmpty())lines.add("No details");return lines;
    }
    private boolean drawAlertIcon(Canvas c,CoverAlert a,float x,float y,int size) {
        if(!notificationIcons||!alertIdentityVisible(a))return false;
        try {Context ctx=(Context)hudField(navRoot,"mContext");Drawable icon=ctx.getPackageManager().getApplicationIcon(a.pkg);int l=Math.round(x-size/2f),t=Math.round(y-size/2f);icon.setBounds(l,t,l+size,t+size);icon.draw(c);return true;}catch(Throwable ignored){return false;}
    }
    private void redrawAlertsIfVisible() {
        if(lockedAlerts && canTick() && lockedAlertAllowed(navRoot)) redrawPopupFrame();
        else if (navigationAllowed() && canTick() && (menuPage == 0 || menuPage == 2)) submitNavigation();
    }

    private void drawAlertList(Canvas c, Paint p) {
        p.setColor(themeInk());
        if (!alertListAllowed()) {
            c.drawText("Alerts hidden", 6, 42, p);
            c.drawText("by privacy settings", 6, 58, p);
            return;
        }
        java.util.ArrayList<CoverAlert> list = visibleAlerts();
        if (list.isEmpty()) {
            c.drawText("No new alerts", 6, 44, p);
            return;
        }
        alertSelection = Math.max(0, Math.min(alertSelection, list.size()-1));
        if (alertDetail) {
            CoverAlert a=null; for(CoverAlert item:list) if(item.key.equals(alertActionKey)){a=item;break;}
            if(a==null){alertDetail=false;alertActionKey=null;drawAlertList(c,p);return;}
            boolean icon=drawAlertIcon(c,a,13,31,16);
            horizon.text(c,p,alertLabel(a),icon?24:6,35,11,themeInk(),true,Paint.Align.LEFT,icon?98:116);
            if(!alertDismissMenu){
                java.util.ArrayList<String> lines=alertLines(a);int pages=Math.max(1,(lines.size()+5)/6);alertTextPage=Math.min(alertTextPage,pages-1);
                for(int i=alertTextPage*6;i<Math.min(lines.size(),alertTextPage*6+6);i++)horizon.text(c,p,lines.get(i),6,48+(i-alertTextPage*6)*12,10,themeInk(),false,Paint.Align.LEFT,116);
                horizon.text(c,p,(alertTextPage+1)+" / "+pages,122,117,8,themeMuted(),false,Paint.Align.RIGHT,116);return;
            }
            horizon.text(c,p,"Dismiss notification",6,52,9,themeMuted(),false,Paint.Align.LEFT,116);
            horizonRow(c,p,4,58,124,80,!alertClearAll,3);
            horizonRow(c,p,4,83,124,105,alertClearAll,3);
            horizon.text(c,p,"Clear this",10,72,11,!alertClearAll?accentColor():themeInk(),false,Paint.Align.LEFT,110);
            horizon.text(c,p,"Clear all shown",10,97,11,alertClearAll?accentColor():themeInk(),false,Paint.Align.LEFT,110);
            horizon.text(c,p,"Hold to confirm",6,116,9,themeMuted(),false,Paint.Align.LEFT,116);
            return;
        }
        if(gridMenu){unifiedDataGrid(c,list,false,false);return;}
        pageIndicator(c,alertSelection,list.size(),3);
        if(horizonUI){horizon.alerts(c,list);return;}
        int first = (alertSelection / 3) * 3;
        for (int i = first; i < Math.min(first + 3, list.size()); i++) {
            float y = 20 + (i-first)*30;
            boolean selected = i == alertSelection;
            horizonRow(c,p,4,y,124,y+28,selected,5);
            p.setColor(selected ? accentColor() : themeInk());
            p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(11);
            boolean icon=drawAlertIcon(c,list.get(i),17,y+14,18);
            c.drawText(fitAlertText(alertLabel(list.get(i)), p, icon?90:110), icon?30:9, y+12, p);
            p.setTypeface(Typeface.DEFAULT); p.setTextSize(10);
            c.drawText(fitAlertText(alertSummary(list.get(i)),p,icon?90:110),icon?30:9,y+23,p);
        }
        p.setColor(themeInk()); p.setTextSize(10);
        p.setTextAlign(Paint.Align.RIGHT);
        c.drawText((alertSelection+1) + "/" + list.size(), 123, 118, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private String fitAlertText(String text, Paint p, float width) {
        if (p.measureText(text) <= width) return text;
        while (text.length() > 0 && p.measureText(text + "…") > width)
            text = text.substring(0, text.length()-1);
        return text + "…";
    }

    private volatile int menuPage;
    private int selection;
    private final String[] menuItems = {"Notifications", "Music", "Controls", "Recent calls", "Settings", "Contacts"};

    // Settings stays within page 6, preserving the existing navigation state machine.
    private final String[] settingNames = {"Appearance", "Clock & widgets", "Notifications", "Security & privacy", "Display", "Menu customization", "About"};
    private final String[] accentNames = {"Emerald", "Ocean", "Crimson", "Amber", "Violet", "Rose", "Cyan", "White"};
    private final int[] accentColors = {0xff21c769, 0xff389bff, 0xffff454f, 0xffffb020,
        0xffa66cff, 0xffff69b4, 0xff22d3ee, 0xffffffff};
    private static final int[] LIGHT_ACCENT_COLORS = {0xff087539,0xff005db6,0xffb51f35,0xff875000,
        0xff7135bd,0xffa62670,0xff007783,0xff333333};
    private int menuEditSelection, menuEditAction = -1;
    private int[] menuOrder = {2,3,4,5,7,6};
    private int menuHidden;
    private int settingsSelection, settingsSection = -1, accentSelection;
    private boolean resetConfirm;
    private volatile int accentIndex;
    private volatile boolean preferencesLoaded;
    private volatile boolean gridMenu, lightTheme, hudAccent, softkeyAccent, hideCallIdentity, restrictQuickSettings;
    private int appearanceSelection, securitySelection;
    private volatile boolean horizonUI=true, musicLockScreen=false;
    private volatile boolean musicLockDeferred = true;
    private boolean accentPicker;
    private boolean isLight() { loadCoverPreferences(); return lightTheme; }
    private int themeBg() { return isLight() ? 0xffffffff : 0xff000000; }
    private int themeInk() { return isLight() ? 0xff151515 : 0xffffffff; }
    private int themeMuted() { return isLight() ? 0xff606060 : 0xffcccccc; }
    private int themeSurface() { return isLight() ? (horizonUI?0xffeeeeee:0xffe5e5e5) : (horizonUI?0xff191919:0xff333333); }
    private final HorizonRenderer horizon = new HorizonRenderer();
    private final class HorizonRenderer {
        private Paint paint() { return new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG); }
        private void text(Canvas c,Paint p,String value,float x,float y,float size,int color,boolean bold,Paint.Align align,float width) {
            p.setStyle(Paint.Style.FILL); p.setShader(null); p.setColor(color); p.setTypeface(bold?Typeface.DEFAULT_BOLD:Typeface.DEFAULT); p.setTextSize(size); p.setTextAlign(align);
            String clean=value==null?"":value.replace('\n',' ');
            if(width>=35 && size<=13 && p.measureText(clean)>width)p.setTextSize(Math.max(7f,size*width/p.measureText(clean)));
            c.drawText(fitAlertText(clean,p,width),x,y,p); p.setTextAlign(Paint.Align.LEFT);
        }
        private void line(Canvas c,Paint p,float x,float y,float end,int color) { p.setStyle(Paint.Style.FILL);p.setColor(color);c.drawRect(x,y,end,y+1,p); }
        private int divider(){return isLight()?0xffe5e5e5:0xff242424;}
        private void row(Canvas c,Paint p,float x,float y,float r,float b,boolean selected,boolean card) {
            p.setStyle(Paint.Style.FILL);if(selected||card){p.setColor(selected?accentShade():themeSurface());c.drawRoundRect(x,y,r,b,card?3:2,card?3:2,p);}
            if(selected){p.setColor(accentColor());c.drawRect(x,y,x+2,b,p);}
            if(!card)line(c,p,x+18,b,r,divider());
        }
        private void tile(Canvas c,Paint p,float x,float y,float w,float h,boolean selected,boolean active) {
            p.setStyle(Paint.Style.FILL);p.setColor(selected||active?accentShade():themeSurface());c.drawRoundRect(x,y,x+w,y+h,3,3,p);
            if(selected){p.setColor(accentColor());c.drawRect(x,y+h-1.5f,x+w,y+h,p);}
        }
        private void menu(Canvas c,int[] ids,boolean grid) {
            Paint p=paint();String[] labels={"Alerts","Music","Controls","Calls","Settings","Contacts"};
            for(int i=0;i<ids.length;i++){
                boolean selected=i==selection; int ink=selected?accentColor():themeInk();
                if(grid){float x=4+(i%2)*61,y=20+(i/2)*32;if(i==ids.length-1&&ids.length%2==1)x=34.5f;
                    tile(c,p,x,y,59,29,selected,false);p.setColor(ink);drawMenuGlyph(c,p,ids[i],x+29.5f,y+9);
                    text(c,p,labels[ids[i]-2],x+29.5f,y+24,9,ink,false,Paint.Align.CENTER,55);
                }else{float y=19+i*16;row(c,p,4,y,124,y+14,selected,false);p.setColor(selected?accentColor():themeMuted());drawMenuGlyph(c,p,ids[i],13,y+7);
                    text(c,p,menuItems[ids[i]-2],24,y+11,10,ink,false,Paint.Align.LEFT,96);}
            }
        }
        private void settingsRoot(Canvas c){Paint p=paint();for(int i=0;i<settingNames.length;i++){float y=19+i*14;boolean selected=i==settingsSelection;int ink=selected?accentColor():themeInk();row(c,p,4,y,124,y+13,selected,false);p.setColor(selected?accentColor():themeMuted());drawMenuGlyph(c,p,preferenceGlyph(settingNames[i]),13,y+6.5f);text(c,p,settingNames[i],23,y+10,10,ink,false,Paint.Align.LEFT,88);text(c,p,"›",119,y+10,11,themeMuted(),false,Paint.Align.RIGHT,9);}}
        private void preferences(Canvas c,String[] names,String[] values,int selected){Paint p=paint();int step=names.length>=7?14:names.length==6?15:19;for(int i=0;i<names.length;i++){float y=18+i*step;boolean active=i==selected;int ink=active?accentColor():themeInk();row(c,p,4,y,124,y+step-2,active,false);p.setColor(active?accentColor():themeMuted());drawMenuGlyph(c,p,preferenceGlyph(names[i]),13,y+(step-2)/2f);p.setTextSize(8);float vw=Math.min(48,p.measureText(values[i]));text(c,p,names[i],23,y+step/2f+2.5f,9,ink,false,Paint.Align.LEFT,96-vw-4);text(c,p,values[i],121,y+step/2f+2.5f,8,active?accentColor():themeMuted(),false,Paint.Align.RIGHT,48);}if(!settingsNotice.isEmpty()&&names.length<7)text(c,p,settingsNotice,5,116,9,themeMuted(),false,Paint.Align.LEFT,118);}
        private void controls(Canvas c){Paint p=paint();String[] labels=quickNames;for(int i=0;i<quickNames.length;i++){float x=4+i%2*61,y=19+i/2*31;String state=quickState(i);boolean active="ON".equals(state)||"Ring".equals(state)||"Vibrate".equals(state), selected=i==quickSelection;tile(c,p,x,y,59,29,selected,active);p.setColor(active||selected?accentColor():themeMuted());drawHorizonControlGlyph(c,p,i,x+29.5f,y+8);text(c,p,labels[i],x+29.5f,y+19,8,selected?accentColor():themeInk(),false,Paint.Align.CENTER,55);text(c,p,state,x+29.5f,y+26,7,active?accentColor():themeMuted(),false,Paint.Align.CENTER,55);}if(SystemClock.uptimeMillis()<quickNoticeUntil)text(c,p,quickNotice,5,116,8,themeMuted(),false,Paint.Align.LEFT,118);}
        private void alerts(Canvas c,java.util.ArrayList<CoverAlert> list){Paint p=paint();int first=alertSelection/3*3;for(int i=first;i<Math.min(first+3,list.size());i++){float y=20+(i-first)*30;boolean selected=i==alertSelection;row(c,p,4,y,124,y+28,selected,true);p.setColor(selected?accentShade():themeBg());c.drawCircle(19,y+14,9,p);p.setColor(selected?accentColor():themeMuted());if(!drawAlertIcon(c,list.get(i),19,y+14,18))drawMenuGlyph(c,p,2,19,y+14);text(c,p,alertLabel(list.get(i)),33,y+12,11,themeInk(),true,Paint.Align.LEFT,87);text(c,p,alertSummary(list.get(i)),33,y+23,8,themeMuted(),false,Paint.Align.LEFT,87);}text(c,p,(alertSelection+1)+" / "+list.size(),123,116,9,themeMuted(),false,Paint.Align.RIGHT,118);}
        private void contacts(Canvas c){Paint p=paint();int first=callSelection/3*3;for(int i=first;i<Math.min(first+3,recentCalls.size());i++){RecentCall item=recentCalls.get(i);float y=20+(i-first)*30;boolean selected=i==callSelection;row(c,p,4,y,124,y+28,selected,true);String name=callName(item,true);p.setColor(selected?accentShade():themeBg());c.drawCircle(19,y+14,9,p);text(c,p,name.isEmpty()?"?":name.substring(0,name.offsetByCodePoints(0,1)).toUpperCase(Locale.ROOT),19,y+18,10,selected?accentColor():themeInk(),true,Paint.Align.CENTER,17);text(c,p,name,33,y+12,11,themeInk(),true,Paint.Align.LEFT,item.favorite?75:87);text(c,p,item.number,33,y+23,8,themeMuted(),false,Paint.Align.LEFT,87);if(item.favorite)drawFavoriteStar(c,116,y+9,4.5f);}text(c,p,(callSelection+1)+" / "+recentCalls.size(),123,116,9,themeMuted(),false,Paint.Align.RIGHT,118);}
        private void weather(Canvas c,WeatherData w){Paint p=paint();text(c,p,w.place,6,28,9,themeMuted(),false,Paint.Align.LEFT,weatherStale(w)?78:116);if(weatherStale(w))text(c,p,"Cached",122,28,8,themeMuted(),false,Paint.Align.RIGHT,36);int save=c.save();c.translate(97,49);c.scale(1.35f,1.35f);drawWeatherIcon(c,p,0,0,w);c.restoreToCount(save);text(c,p,weatherTemp(w.temp),6,62,30,themeInk(),true,Paint.Align.LEFT,76);text(c,p,weatherCondition(w.code),6,76,10,themeMuted(),false,Paint.Align.LEFT,116);line(c,p,6,83,122,accentColor());text(c,p,"HIGH",6,94,8,themeMuted(),false,Paint.Align.LEFT,50);text(c,p,"LOW",70,94,8,themeMuted(),false,Paint.Align.LEFT,50);text(c,p,weatherTemp(w.high),6,108,14,themeInk(),true,Paint.Align.LEFT,58);text(c,p,weatherTemp(w.low),70,108,14,themeInk(),true,Paint.Align.LEFT,52);text(c,p,"Open-Meteo / GeoNames",122,118,7,themeMuted(),false,Paint.Align.RIGHT,116);}
        private void softkeys(Canvas c,String left,String right){Paint p=paint();p.setColor(themeBg());c.drawRect(0,120,128,140,p);line(c,p,4,121,124,divider());text(c,p,left,6,134,9,themeInk(),false,Paint.Align.LEFT,55);text(c,p,right,122,134,9,softkeyInk(),false,Paint.Align.RIGHT,66);}
        private void action(Canvas c,String label,int x,int end,int color){Paint p=paint();line(c,p,x,120,end,divider());text(c,p,label,(x+end)/2f,132,10,color,true,Paint.Align.CENTER,end-x-4);line(c,p,x+3,136,end-3,color);}

        private void medallion(Canvas c,Paint p,int color,int glyph,float y){
            p.setColor(color);p.setAlpha(30);c.drawCircle(64,y,22,p);p.setAlpha(255);
            int save=c.save();try{c.translate(64,y);c.scale(2.1f,2.1f);p.setColor(color);drawMenuGlyph(c,p,glyph,0,0);}finally{c.restoreToCount(save);}
        }
        private void call(Canvas c,String title,String name,String number,String duration,String left,String right){
            c.drawColor(themeBg());Paint p=paint();boolean incoming=callThemeAction(left)==1||callThemeAction(right)==1;
            if(hideCallIdentity){name="Private caller";number=null;}
            String caller=name==null||name.trim().isEmpty()?number:name;if(caller==null||caller.trim().isEmpty())caller="Unknown caller";
            String heading=title==null||title.trim().isEmpty()?(incoming?"Incoming call":"Call"):title;
            text(c,p,heading.toUpperCase(Locale.ROOT),64,14,9,themeMuted(),true,Paint.Align.CENTER,116);
            medallion(c,p,accentColor(),5,45);
            text(c,p,caller,64,83,16,themeInk(),true,Paint.Align.CENTER,116);
            if(number!=null&&!number.equals(caller))text(c,p,number,64,97,10,themeMuted(),false,Paint.Align.CENTER,116);
            if(!incoming&&duration!=null&&!duration.trim().isEmpty())text(c,p,duration,64,113,12,isLight()?0xff087539:0xff21c769,true,Paint.Align.CENTER,116);
            drawNativeCallButton(c,p,left,3,62);drawNativeCallButton(c,p,right,66,125);
        }
        private void alarm(Canvas c,String time,String title,String left,String right){
            c.drawColor(themeBg());Paint p=paint();int amber=isLight()?0xff875000:0xffffb020;
            text(c,p,"ALARM",64,14,9,amber,true,Paint.Align.CENTER,116);p.setColor(amber);p.setAlpha(30);c.drawCircle(64,44,22,p);p.setAlpha(255);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.8f);p.setStrokeCap(Paint.Cap.ROUND);
            c.drawCircle(64,44,13,p);c.drawLine(64,36,64,44,p);c.drawLine(64,44,71,48,p);c.drawLine(48,30,54,25,p);c.drawLine(74,25,80,30,p);p.setStyle(Paint.Style.FILL);
            text(c,p,time==null||time.trim().isEmpty()?"Alarm":time,64,83,28,themeInk(),true,Paint.Align.CENTER,116);
            text(c,p,title,64,100,10,themeMuted(),false,Paint.Align.CENTER,116);drawAlarmButton(c,p,left,3,62);drawAlarmButton(c,p,right,66,125);
        }
        private void popup(Canvas c,String label,Drawable icon){
            Paint p=paint();if(icon==null)medallion(c,p,accentColor(),2,40);else{p.setColor(accentShade());c.drawCircle(64,40,22,p);icon.setBounds(49,25,79,55);icon.draw(c);}
            text(c,p,label,64,80,16,themeInk(),true,Paint.Align.CENTER,116);text(c,p,"New notification",64,94,10,themeMuted(),false,Paint.Align.CENTER,116);
            if(notificationProgress){p.setColor(themeSurface());c.drawRect(6,111,122,113,p);float ratio=Math.max(0f,Math.min(1f,(popupUntil-SystemClock.uptimeMillis())/(float)Math.max(1,popupLength)));p.setColor(accentColor());c.drawRect(6,111,6+116*ratio,113,p);}
        }
        private void contactDetail(Canvas c,RecentCall r,boolean identity){
            Paint p=paint();boolean confirming=callbackConfirmActive()&&identity;if(!confirming)clearCallbackConfirmation();
            text(c,p,confirming?"Confirm call":callType(r.type),6,32,10,confirming?accentColor():callColor(r.type),true,Paint.Align.LEFT,116);
            text(c,p,callName(r,identity),6,53,15,themeInk(),true,Paint.Align.LEFT,116);
            if(identity)text(c,p,r.number,6,68,11,themeMuted(),false,Paint.Align.LEFT,116);
            line(c,p,6,77,122,divider());
            if(confirming)text(c,p,"Call this contact?",6,95,11,accentColor(),true,Paint.Align.LEFT,116);
            else {if(r.date>0){text(c,p,callDate(r.date,"MMM d, HH:mm"),6,91,10,themeMuted(),false,Paint.Align.LEFT,116);text(c,p,"Duration: "+r.duration/60+":"+String.format(Locale.ROOT,"%02d",r.duration%60),6,104,10,themeMuted(),false,Paint.Align.LEFT,116);}text(c,p,identity?callbackNotice:"Identity hidden",6,116,8,themeMuted(),false,Paint.Align.LEFT,116);}
        }
        private void recent(Canvas c,boolean identity){
            if(callDetail){contactDetail(c,recentCalls.get(callSelection),identity);return;}Paint p=paint();int first=callSelection/3*3;
            for(int i=first;i<Math.min(first+3,recentCalls.size());i++){RecentCall r=recentCalls.get(i);float y=20+(i-first)*30;row(c,p,4,y,124,y+28,i==callSelection,true);p.setColor(callColor(r.type));p.setStrokeWidth(1.5f);p.setStrokeCap(Paint.Cap.ROUND);if(r.type==2){c.drawLine(12,y+19,22,y+9,p);c.drawLine(16,y+9,22,y+9,p);c.drawLine(22,y+9,22,y+15,p);}else{c.drawLine(22,y+9,12,y+19,p);c.drawLine(12,y+13,12,y+19,p);c.drawLine(12,y+19,18,y+19,p);}text(c,p,callName(r,identity),32,y+12,11,themeInk(),true,Paint.Align.LEFT,88);text(c,p,callType(r.type)+" · "+callDate(r.date,"HH:mm"),32,y+23,8,callColor(r.type),false,Paint.Align.LEFT,88);}
            text(c,p,(callSelection+1)+" / "+recentCalls.size(),123,116,9,themeMuted(),false,Paint.Align.RIGHT,116);
        }
        private void clock(Canvas c,int face){
            Paint p=paint();Calendar now=Calendar.getInstance();int ink=clockAccent?accentColor():themeInk(), secInk=secondsAccent?accentColor():themeMuted();String t=new SimpleDateFormat(clock24Hour?"HH:mm":"h:mm",Locale.US).format(now.getTime());String sub=(hideSeconds?"":new SimpleDateFormat("ss",Locale.US).format(now.getTime()))+(!hideSeconds&&!clock24Hour?"  ":"")+(clock24Hour?"":new SimpleDateFormat("a",Locale.US).format(now.getTime()));
            if(face==3||face==4){if(!hideDate)text(c,p,new SimpleDateFormat("EEE, MMM dd",Locale.US).format(now.getTime()).toUpperCase(Locale.US),64,22,10,themeMuted(),false,Paint.Align.CENTER,118);if(face==4){p.setTypeface(Typeface.MONOSPACE);p.setColor(ink);p.setTextSize(34);p.setTextAlign(Paint.Align.CENTER);c.drawText(t,64,67,p);p.setTextAlign(Paint.Align.LEFT);}else text(c,p,t,64,67,40,ink,true,Paint.Align.CENTER,120);text(c,p,sub,64,85,13,secInk,false,Paint.Align.CENTER,116);line(c,p,44,96,84,accentColor());return;}
            boolean hybrid=face==5;float cy=hybrid?36:55,r=hybrid?28:41;
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);p.setColor(face==1?accentColor():themeMuted());if(face!=2)c.drawCircle(64,cy,r+2,p);
            for(int i=0;i<60;i++){boolean major=i%5==0;if(face==2&&!major)continue;double a=Math.toRadians(i*6);float inner=r-(major?5:2);p.setColor(major?ink:themeMuted());p.setStrokeWidth(major?1.5f:.6f);c.drawLine(64+inner*(float)Math.sin(a),cy-inner*(float)Math.cos(a),64+r*(float)Math.sin(a),cy-r*(float)Math.cos(a),p);}
            if(face==1){text(c,p,"12",64,cy-r+15,9,ink,true,Paint.Align.CENTER,20);text(c,p,"3",64+r-13,cy+3,9,ink,true,Paint.Align.CENTER,10);text(c,p,"6",64,cy+r-10,9,ink,true,Paint.Align.CENTER,10);text(c,p,"9",64-r+13,cy+3,9,ink,true,Paint.Align.CENTER,10);}
            drawHand(c,p,64,cy,(now.get(Calendar.HOUR)+now.get(Calendar.MINUTE)/60f)*30,r*.55f,3,ink);drawHand(c,p,64,cy,now.get(Calendar.MINUTE)*6,r*.80f,2,ink);if(!hideSeconds)drawHand(c,p,64,cy,now.get(Calendar.SECOND)*6,r*.9f,1,secInk);p.setStyle(Paint.Style.FILL);p.setColor(ink);c.drawCircle(64,cy,2.2f,p);
            if(hybrid){text(c,p,t,64,91,25,ink,true,Paint.Align.CENTER,116);text(c,p,sub,64,103,9,secInk,false,Paint.Align.CENTER,116);}if(!hideDate)text(c,p,new SimpleDateFormat("EEE, MMM dd",Locale.US).format(now.getTime()).toUpperCase(Locale.US),64,116,10,themeMuted(),false,Paint.Align.CENTER,118);
        }
        private void widget(Canvas c,int mode,String title,String subtitle,Bitmap art,boolean playing){int saved=c.save();try{c.scale(c.getWidth()/128f,c.getHeight()/140f);c.clipRect(0,0,128,120);c.drawColor(themeBg());int f=c.save();try{c.translate(19.2f,0);c.scale(.70f,.70f);clock(c,clockFace);}finally{c.restoreToCount(f);}Paint p=paint();line(c,p,8,83,120,divider());p.setColor(accentColor());c.drawRect(5,90,7,114,p);if(mode==1&&art!=null&&!art.isRecycled()){int w=art.getWidth(),h=art.getHeight(),sz=Math.min(w,h);c.drawBitmap(art,new android.graphics.Rect((w-sz)/2,(h-sz)/2,(w+sz)/2,(h+sz)/2),new android.graphics.RectF(10,89,35,114),p);}else{p.setColor(accentColor());if(mode==3)drawWeatherIcon(c,p,22,102,weatherCurrent());else drawMenuGlyph(c,p,mode==1?3:2,22,102);}text(c,p,title,40,99,mode==3?14:10,themeInk(),true,Paint.Align.LEFT,mode==1?65:82);text(c,p,subtitle,40,111,9,themeMuted(),false,Paint.Align.LEFT,mode==1?65:82);if(mode==1&&playing){p.setColor(accentColor());c.drawRect(111,96,114,107,p);c.drawRect(117,96,120,107,p);}}finally{c.restoreToCount(saved);}}
        private void lockFooter(Canvas c,boolean immersive){Paint p=paint();int ink=immersive?Color.WHITE:themeInk();p.setColor(ink);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.2f);c.drawRoundRect(115,3,121,10,3,3,p);c.drawRoundRect(112,9,124,18,2,2,p);p.setStyle(Paint.Style.FILL);p.setColor(immersive?Color.BLACK:themeBg());c.drawRect(0,120,128,140,p);line(c,p,4,121,124,immersive?0xff303030:divider());boolean combo=twoKeyUnlock();long start=combo?-1L:rightHoldStart,elapsed=start<0?0:SystemClock.uptimeMillis()-start;if(start<0 && lockedAlertAllowed(navRoot) && orbitListener!=null)text(c,p,"Alerts",6,134,9,softkeyInk(),false,Paint.Align.LEFT,55);if(start>=0&&elapsed<=10000&&!nativeUnlockDone){int remaining=(int)Math.max(0,(UNLOCK_HOLD_MS-elapsed+999)/1000);text(c,p,remaining>0?remaining+"s":"Release",6,134,9,ink,false,Paint.Align.LEFT,55);}text(c,p,"Unlock",122,134,9,immersive?Color.WHITE:softkeyInk(),false,Paint.Align.RIGHT,72);}
        private void zip(Canvas c){Paint p=paint();text(c,p,"US ZIP code",6,37,10,themeMuted(),false,Paint.Align.LEFT,116);for(int i=0;i<5;i++){float x=6+i*24;tile(c,p,x,47,20,30,i==weatherDigit,false);text(c,p,weatherDraft.substring(i,i+1),x+10,69,20,i==weatherDigit?accentColor():themeInk(),true,Paint.Align.CENTER,20);}text(c,p,"Tap digit / hold advance",6,93,9,themeMuted(),false,Paint.Align.LEFT,116);text(c,p,"Hold last digit to save",6,105,9,themeMuted(),false,Paint.Align.LEFT,116);}
        private void music(Canvas c,MediaMetadata meta,PlaybackState state,boolean playing,String title,String artist){Paint p=paint();c.drawColor(Color.BLACK);Bitmap art=musicArtwork(meta);if(art!=null&&!art.isRecycled()){int w=art.getWidth(),h=art.getHeight(),sw=Math.min(w,Math.max(1,Math.round(h*128f/120f))),sh=Math.min(h,Math.max(1,Math.round(w*120f/128f)));int x=(w-sw)/2,y=(h-sh)/2;c.drawBitmap(art,new android.graphics.Rect(x,y,x+sw,y+sh),new android.graphics.RectF(0,0,128,120),p);}else{p.setColor(0xff202020);c.drawRect(0,0,128,120,p);p.setColor(accentColors[accentIndex]);drawMenuGlyph(c,p,3,64,38);}p.setShader(new android.graphics.LinearGradient(0,34,0,104,new int[]{0x00000000,0xd9000000,0xff000000},new float[]{0,.66f,1},android.graphics.Shader.TileMode.CLAMP));c.drawRect(0,34,128,120,p);p.setShader(null);text(c,p,title==null?"Unknown track":title,6,71,15,Color.WHITE,true,Paint.Align.LEFT,116);text(c,p,artist==null?"Unknown artist":artist,6,83,10,0xffcccccc,false,Paint.Align.LEFT,116);long duration=meta==null?0:meta.getLong(MediaMetadata.METADATA_KEY_DURATION);double pos=state==null?-1:state.getPosition();if(pos>=0&&playing&&state.getLastPositionUpdateTime()>0)pos+=Math.max(0,SystemClock.elapsedRealtime()-state.getLastPositionUpdateTime())*state.getPlaybackSpeed();if(duration>0&&pos>=0)pos=Math.min(duration,pos);p.setColor(0xff444444);c.drawRect(6,91,122,93,p);if(duration>0&&pos>=0){p.setColor(accentColors[accentIndex]);c.drawRect(6,91,6+116*(float)Math.max(0,Math.min(1,pos/duration)),93,p);}text(c,p,musicTime((long)pos),6,102,8,0xffcccccc,false,Paint.Align.LEFT,55);text(c,p,musicTime(duration>0?duration:-1),122,102,8,0xffcccccc,false,Paint.Align.RIGHT,55);for(int i=0;i<3;i++){int x=32+i*32,color=i==musicSelection?accentColors[accentIndex]:Color.WHITE;if(i==musicSelection){p.setColor(color);c.drawRect(x-10,117,x+10,119,p);}if(!musicActionSupported(state,i))text(c,p,"--",x,114,8,0xffaaaaaa,false,Paint.Align.CENTER,20);else{int saved=c.save();try{c.translate(x,111);c.scale(.65f,.65f);p.setColor(color);drawTransportGlyph(c,p,i,playing,0,0);}finally{c.restoreToCount(saved);}}}}
    }

    private void horizonRow(Canvas c,Paint p,float x,float y,float r,float b,boolean selected,float radius) {
        if(!horizonUI){p.setColor(selected?accentShade():themeSurface());c.drawRoundRect(x,y,r,b,radius,radius,p);return;}
        if(selected){p.setColor(accentShade());c.drawRoundRect(x,y,r,b,2,2,p);p.setColor(accentColor());c.drawRect(x,y,x+2,b,p);}
        else if(b-y>=24){p.setColor(themeSurface());c.drawRoundRect(x,y,r,b,3,3,p);}
        if(b-y<24){p.setColor(isLight()?0xffe5e5e5:0xff242424);c.drawRect(x+18,b,r,b+.5f,p);}
    }
    private int contrastInk(int color) {
        double l=0.2126*linear(Color.red(color))+0.7152*linear(Color.green(color))+0.0722*linear(Color.blue(color));
        return l>0.179 ? 0xff000000 : 0xffffffff;
    }
    private double linear(int channel) { double v=channel/255.0; return v<=0.04045?v/12.92:Math.pow((v+0.055)/1.055,2.4); }
    private int softkeyInk() { loadCoverPreferences(); return softkeyAccent ? accentColor() : themeInk(); }
    private int hudInk() { return hudAccent ? accentColor() : themeInk(); }
    // Keep the request pending if the cover is asleep; never wake or unlock it.
    private boolean themeHudPending;
    private int themeHudRetries;
    private final Runnable themeHudRetry = () -> flushThemeHud();
    private void refreshThemeHud() {
        themeHudPending=true; themeHudRetries=3;
        if(liveHandler!=null){liveHandler.removeCallbacks(themeHudRetry);liveHandler.post(themeHudRetry);}
    }
    private void flushThemeHud() {
        if(!themeHudPending)return;
        try {
            Object root=notificationRoot!=null?notificationRoot:navRoot;
            if(root==null||updateMethod==null||displayOnField==null||!displayOnField.getBoolean(root))return;
            updateMethod.invoke(root,customHud(root),0);
            if(--themeHudRetries>0 && liveHandler!=null)liveHandler.postDelayed(themeHudRetry,250L);
            else themeHudPending=false;
            Log.i(TAG,"HUD theme submitted locked="+hudOn(root,"mExtLockState"));
        } catch(Throwable t) { themeHudPending=false;Log.w(TAG,"SETTINGS HUD refresh failed",t); }
    }
    private void saveThemeOption(String key, boolean value) {
        try {
            if(coverPreferences().edit().putBoolean(key,value).commit()) {
                preferencesLoaded=false; loadCoverPreferences(); settingsNotice="Saved"; refreshThemeHud();
            } else settingsNotice="Save failed";
        } catch(Throwable t) { settingsNotice="Save failed"; Log.w(TAG,"SETTINGS theme save failed",t); }
    }
    // Shared paged layout. Selection remains an absolute index in the existing controller.
    private void pageIndicator(Canvas c,int selected,int count,int perPage) {
        int pages=(count+perPage-1)/perPage;if(pages<=1)return;
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);p.setColor(themeBg());c.drawRect(94,0,128,17,p);
        horizon.text(c,p,(selected/perPage+1)+"/"+pages,123,13,9,accentColor(),true,Paint.Align.RIGHT,32);
        int shown=Math.min(8,pages), current=selected/perPage, start=Math.max(0,Math.min(current-3,pages-shown));
        float x=64-(shown*8-2)/2f;
        for(int j=0;j<shown;j++){p.setColor(start+j==current?accentColor():themeSurface());c.drawRoundRect(x+j*8,116,x+j*8+6,118,1,1,p);}
    }
    private void unifiedTile(Canvas c,Paint p,float x,float y,boolean selected,boolean active){
        if(horizonUI){horizon.tile(c,p,x,y,59,29,selected,active);return;}
        p.setStyle(Paint.Style.FILL);p.setColor(selected||active?accentShade():themeSurface());c.drawRoundRect(x,y,x+59,y+29,6,6,p);
        if(selected){p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1);p.setColor(accentColor());c.drawRoundRect(x+.5f,y+.5f,x+58.5f,y+28.5f,6,6,p);p.setStyle(Paint.Style.FILL);}
    }
    private void unifiedGlyph(Canvas c,Paint p,int id,float x,float y,float scale){
        int save=c.save();c.translate(x,y);c.scale(scale,scale);
        Paint q=new Paint(p);q.setStyle(Paint.Style.STROKE);q.setStrokeWidth(1);q.setStrokeCap(Paint.Cap.ROUND);q.setStrokeJoin(Paint.Join.ROUND);
        android.graphics.Path a=new android.graphics.Path();
        if(id==11){a.moveTo(0,-6);a.cubicTo(-8,-6,-8,6,-1,6);a.quadTo(2,6,1,3);a.quadTo(0,1,4,1);a.quadTo(8,1,6,-3);a.quadTo(4,-6,0,-6);a.close();c.drawPath(a,q);q.setStyle(Paint.Style.FILL);c.drawCircle(-3,-2,.8f,q);c.drawCircle(0,-3.5f,.8f,q);c.drawCircle(3,-2,.8f,q);c.drawCircle(-4,1.5f,.8f,q);}
        else if(id==8){a.moveTo(0,-6);a.lineTo(5,-4);a.lineTo(5,0);a.quadTo(5,4,0,6);a.quadTo(-5,4,-5,0);a.lineTo(-5,-4);a.close();c.drawPath(a,q);c.drawRoundRect(-2,-.5f,2,3, .6f,.6f,q);c.drawArc(-1.5f,-3,1.5f,1,180,180,false,q);}
        else if(id==13){for(int i=0;i<4;i++){float xx=-5+i%2*6,yy=-5+i/2*6;c.drawRoundRect(xx,yy,xx+4,yy+4,.7f,.7f,q);}}
        else if(id>=20&&id<26)drawHorizonControlGlyph(c,p,id-20,0,0);
        else drawMenuGlyph(c,p,id,0,0);
        c.restoreToCount(save);
    }
    private int unifiedPreferenceGlyph(String name){String n=name.toLowerCase(Locale.ROOT);return n.contains("layout")||n.contains("main menu")||n.contains("interface style")||n.contains("menu customization")?13:preferenceGlyph(name);}
    private String gridLabel(String name,boolean value) {
        switch(name){
            case "Status bar color": return "Status color";
            case "Button label color": return "Button color";
            case "Notification privacy": return "Alert privacy";
            case "Keep music unlocked": return "Music unlock";
            case "Keep music screen on": return "Music screen";
            case "Temperature units": return "Temp. units";
            case "Auto-hide widget": return "Auto-hide";
            case "Music lock screen": return "Music lock";
            case "Do not disturb": return "DND";
            case "Show app icons": return "App icons";
            case "Weather location": return "Weather ZIP";
            case "Interface style": return "Style";
            case "Weather settings": return "Weather";
            default: return name;
        }
    }
    private void unifiedGrid(Canvas c,String[] names,String[] values,int[] icons,int selected){
        int first=selected/6*6,end=Math.min(first+6,names.length);Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        for(int i=first;i<end;i++){int j=i-first;float x=4+j%2*61,y=18+j/2*32;if(i==end-1&&(end-first)%2==1)x=34.5f;boolean sel=i==selected;String value=values==null?"":values[i];boolean active=icons!=null&&icons[i]>=20&&icons[i]<26&&("ON".equals(value)||"Ring".equals(value)||"Vibrate".equals(value));unifiedTile(c,p,x,y,sel,active);
            int ink=sel?accentColor():themeInk();p.setColor(sel||active?accentColor():themeMuted());if(names==accentNames){p.setColor(accentColors[i]);c.drawCircle(x+29.5f,y+9,5.5f,p);}else unifiedGlyph(c,p,icons==null?unifiedPreferenceGlyph(names[i]):icons[i],x+29.5f,y+(value.isEmpty()?10:8),value.isEmpty()?1.25f:1.05f);
            String label=gridLabel(names[i],!value.isEmpty());p.setTypeface(sel?Typeface.DEFAULT_BOLD:Typeface.DEFAULT);p.setTextSize(8.5f);
            if(value.isEmpty() && p.measureText(label)>55 && label.contains(" ")){
                int split=label.lastIndexOf(' ',label.length()/2);if(split<1)split=label.indexOf(' ');
                if(split>0){horizon.text(c,p,label.substring(0,split),x+29.5f,y+(value.isEmpty()?21:16),7.5f,ink,sel,Paint.Align.CENTER,55);horizon.text(c,p,label.substring(split+1),x+29.5f,y+(value.isEmpty()?28:23),7.5f,ink,sel,Paint.Align.CENTER,55);}
            }else horizon.text(c,p,label,x+29.5f,y+(value.isEmpty()?24:19),8.5f,ink,sel,Paint.Align.CENTER,55);
            if(!value.isEmpty())horizon.text(c,p,value,x+29.5f,y+26,7,active?accentColor():themeMuted(),false,Paint.Align.CENTER,55);
        }pageIndicator(c,selected,names.length,6);
    }
    private void unifiedDataGrid(Canvas c,java.util.ArrayList<CoverAlert> alerts,boolean identity,boolean contacts){
        int selected=alerts!=null?alertSelection:callSelection,count=alerts!=null?alerts.size():recentCalls.size(),first=selected/6*6,end=Math.min(first+6,count);Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        for(int i=first;i<end;i++){int j=i-first;float x=4+j%2*61,y=18+j/2*32;if(i==end-1&&(end-first)%2==1)x=34.5f;boolean sel=i==selected;unifiedTile(c,p,x,y,sel,false);String name,sub;
            if(alerts!=null){name=alertLabel(alerts.get(i));sub=alertSummary(alerts.get(i));p.setColor(sel?accentColor():themeMuted());if(!drawAlertIcon(c,alerts.get(i),x+29.5f,y+8,14))unifiedGlyph(c,p,2,x+29.5f,y+8,1.05f);}
            else{RecentCall r=recentCalls.get(i);name=callName(r,identity);sub=contacts?(identity&&r.number!=null?r.number:""):callType(r.type);if(contacts){p.setColor(sel?accentShade():themeBg());c.drawCircle(x+29.5f,y+8,6,p);horizon.text(c,p,name.isEmpty()?"?":name.substring(0,name.offsetByCodePoints(0,1)).toUpperCase(Locale.ROOT),x+29.5f,y+11,9,sel?accentColor():themeInk(),true,Paint.Align.CENTER,12);if(r.favorite)drawFavoriteStar(c,x+51,y+7,4.5f);}else{p.setColor(callColor(r.type));unifiedGlyph(c,p,5,x+29.5f,y+8,1.05f);}}
            horizon.text(c,p,name,x+29.5f,y+19,8.5f,sel?accentColor():themeInk(),sel,Paint.Align.CENTER,55);horizon.text(c,p,sub,x+29.5f,y+26,7,themeMuted(),false,Paint.Align.CENTER,55);
        }pageIndicator(c,selected,count,6);
    }
    private void drawPreferenceRows(Canvas c,Paint p,String[] names,String[] values,int selected) {
        if(gridMenu){unifiedGrid(c,names,values,null,selected);return;}
        int total=names.length,absolute=selected;
        if(total>6){int first=selected/6*6;names=java.util.Arrays.copyOfRange(names,first,Math.min(first+6,total));values=java.util.Arrays.copyOfRange(values,first,Math.min(first+6,total));selected-=first;}
        int step=names.length>=6?16:19;
        for(int i=0;i<names.length;i++) {
            float y=18+i*step; boolean active=i==selected;
            horizonRow(c,p,4,y,124,y+step-2,active,4);
            p.setColor(active?accentColor():themeMuted());unifiedGlyph(c,p,unifiedPreferenceGlyph(names[i]),13,y+(step-2)/2f,1);
            p.setTypeface(Typeface.DEFAULT);p.setTextSize(8);
            float vw=Math.min(42,p.measureText(values[i]));float lw=94-vw-3;
            int ink=active?accentColor():themeInk();
            p.setTextSize(9);
            if(p.measureText(names[i])>lw){
                horizon.text(c,p,names[i],23,y+6.5f,8,ink,false,Paint.Align.LEFT,96);
                horizon.text(c,p,values[i],121,y+13,7.5f,active?accentColor():themeMuted(),false,Paint.Align.RIGHT,96);
            }else{
                horizon.text(c,p,names[i],23,y+step/2f+2.5f,9,ink,false,Paint.Align.LEFT,lw);
                horizon.text(c,p,values[i],121,y+step/2f+2.5f,8,active?accentColor():themeMuted(),false,Paint.Align.RIGHT,42);
            }
        }
        if(total<=6&&!settingsNotice.isEmpty())horizon.text(c,p,settingsNotice,5,116,8,themeMuted(),false,Paint.Align.LEFT,118);
        pageIndicator(c,absolute,total,6);
    }
    private int preferenceGlyph(String name) {
        String n=name.toLowerCase(Locale.ROOT);
        if(n.contains("music"))return 3;
        if(n.contains("call")||n.contains("identity"))return 7;
        if(n.contains("privacy")||n.contains("security"))return 8;
        if(n.contains("clock")||n.contains("time")||n.contains("duration")||n.contains("second")||n.contains("date"))return 9;
        if(n.contains("display")||n.contains("brightness")||n.contains("status bar"))return 10;
        if(n.contains("alert")||n.contains("notification")||n.contains("popup"))return 2;
        if(n.contains("color")||n.contains("theme")||n.contains("appearance"))return 11;
        if(n.contains("about"))return 12;
        return 4;
    }

    private final String[] faceNames = {"Classic Analog", "Modern Analog", "Minimal Analog", "Digital", "Retro Digital", "Hybrid"};
    private final String[] clockOptions = {"Clock face", "Clock color", "Seconds color", "Show seconds", "Time format", "Show date", "Home widget", "Auto-hide widget", "Weather settings", "Music lock screen"};
    private static final String[] clockWidgets={"None","Music","Notifications","Weather"};
    private volatile int clockWidget;
    private volatile boolean widgetAutoHide=true;
    private volatile int clockFace;
    private volatile boolean clockAccent, secondsAccent, clock24Hour, hideSeconds, hideDate;
    private int clockSelection, faceSelection;
    private boolean facePreview;

    private String settingsNotice = "";
    private volatile Context orbitContext;
    private boolean orbitRegistered;
    private android.content.SharedPreferences coverPreferences() throws Exception {
        Context ctx=orbitContext;
        if(ctx==null){ctx=(Context)hudField(navRoot!=null?navRoot:notificationRoot,"mContext");if(ctx==null)throw new IllegalStateException("Context unavailable");Context app=ctx.getApplicationContext();orbitContext=ctx=app!=null?app:ctx;}
        return ctx.createDeviceProtectedStorageContext().getSharedPreferences("x320_coverscreen_preferences",Context.MODE_PRIVATE);
    }
    private synchronized void registerOrbitBridge(){
        if(orbitRegistered||orbitContext==null)return;
        try {
            android.content.BroadcastReceiver receiver=new android.content.BroadcastReceiver(){
                @Override public void onReceive(Context context,android.content.Intent intent){
                    if(!OrbitSettings.ACTION.equals(intent.getAction()))return;
                    android.os.ResultReceiver reply=null;
                    try {
                        reply=intent.getParcelableExtra("reply");if(reply==null)return;
                        android.os.Bundle changes=intent.getBundleExtra("changes");
                        android.content.SharedPreferences prefs=coverPreferences();
                        if(changes!=null){
                            OrbitSettings.validate(changes);
                            android.content.SharedPreferences.Editor e=prefs.edit();
                            boolean zipChanged=changes.containsKey("weather_zip")&&!prefs.getString("weather_zip","").equals(changes.getString("weather_zip"));
                            for(String k:changes.keySet()){
                                if(OrbitSettings.global(k))continue;
                                Object v=changes.get(k);if(v instanceof Boolean)e.putBoolean(k,(Boolean)v);else if(v instanceof Integer)e.putInt(k,(Integer)v);else e.putString(k,(String)v);
                            }
                            if(zipChanged)e.remove("weather_cache");
                            if(!e.commit())throw new IllegalStateException("Save failed");
                            if(zipChanged)invalidateWeatherCache();
                            preferencesLoaded=false;loadCoverPreferences();if(!notificationPopups)clearPopup();
                            menuPage=0;selection=0;clearCallbackConfirmation();
                            for(String k:changes.keySet())if(OrbitSettings.global(k)&&!android.provider.Settings.Global.putInt(context.getContentResolver(),k,changes.getInt(k)))throw new IllegalStateException("Display setting failed");
                            refreshThemeHud();
                            if(canTick()&&navigationAllowed())submitNavigation();
                        }
                        android.os.Bundle result=OrbitSettings.snapshot(prefs,context.getContentResolver());result.putString("firmware",android.os.Build.FINGERPRINT);reply.send(0,result);
                    }catch(Throwable t){Log.w(TAG,"Orbit bridge failed",t);if(reply!=null){android.os.Bundle error=new android.os.Bundle();error.putString("error","Request failed; refresh to verify settings");reply.send(1,error);}}
                }
            };
            android.content.IntentFilter filter=new android.content.IntentFilter(OrbitSettings.ACTION);Handler main=new Handler(Looper.getMainLooper());
            if(android.os.Build.VERSION.SDK_INT>=33)orbitContext.registerReceiver(receiver,filter,OrbitSettings.PERMISSION,main,Context.RECEIVER_EXPORTED);else orbitContext.registerReceiver(receiver,filter,OrbitSettings.PERMISSION,main);
            orbitRegistered=true;Log.i(TAG,"Orbit companion bridge registered");
        }catch(Throwable t){once("orbit:bridge","Orbit bridge unavailable: "+t);}
    }
    private synchronized void loadCoverPreferences() {
        if (preferencesLoaded) return;
        try {
            int stored = coverPreferences().getInt("accent_index", 0);
            accentIndex = Math.max(0, Math.min(accentColors.length-1, stored));
            android.content.SharedPreferences prefs = coverPreferences();
            loadMenuLayout(prefs);
            int storedDim=prefs.getInt("display_dimming",100);
            displayDimming=storedDim==25 || storedDim==50 || storedDim==75 ? storedDim : 100;
            gridMenu=prefs.getBoolean("grid_menu",false);
            lightTheme=prefs.getBoolean("light_theme",false);
            horizonUI=prefs.getBoolean("horizon_ui",true);
            musicLockScreen=prefs.getBoolean("music_lock_screen",false);
            hudAccent=prefs.getBoolean("hud_accent",false);
            softkeyAccent=prefs.getBoolean("softkey_accent",false);
            hideCallIdentity=prefs.getBoolean("hide_call_identity",false);
            restrictQuickSettings=prefs.getBoolean("restrict_quick_settings",false);
            musicLockDeferred=prefs.getBoolean("music_lock_deferred",true);
            clockFace = Math.max(0, Math.min(faceNames.length-1, prefs.getInt("clock_face", 0)));
            clockAccent = prefs.getBoolean("clock_accent", false);
            secondsAccent = prefs.getBoolean("seconds_accent", false);
            clock24Hour = prefs.getBoolean("clock_24hour", true);
            hideSeconds = prefs.getBoolean("clock_hide_seconds", false);
            hideDate = prefs.getBoolean("clock_hide_date", false);
            clockWidget = Math.max(0,Math.min(clockWidgets.length-1,prefs.getInt("clock_widget",0)));
            widgetAutoHide = prefs.getBoolean("widget_auto_hide",true);
            weatherZip=prefs.getString("weather_zip",""); weatherF=prefs.getBoolean("weather_f",true); weatherEditing=false;
            notificationPopups = prefs.getBoolean("notification_popups",true);
            notificationWake = prefs.getBoolean("notification_wake",true);
            notificationIcons = prefs.getBoolean("notification_icons",true);
            notificationCount = prefs.getBoolean("notification_count",true);
            notificationProgress = prefs.getBoolean("notification_progress",true);
            notificationDuration = prefs.getInt("notification_duration",5);
            if (notificationDuration!=3 && notificationDuration!=5 && notificationDuration!=10 && notificationDuration!=15) notificationDuration=5;
            notificationPrivacy = Math.max(0,Math.min(2,prefs.getInt("notification_privacy",1)));
            preferencesLoaded = true;
            registerOrbitBridge();
        } catch (Throwable t) { once("settings:load", "SETTINGS preferences unavailable"); }
    }
    private int accentColor() { loadCoverPreferences(); return lightTheme ? LIGHT_ACCENT_COLORS[accentIndex] : accentColors[accentIndex]; }
    private int accentShade() {
        int color = accentColor();
        if(horizonUI){int base=lightTheme?255:0;float a=lightTheme?.13f:.16f;return Color.rgb(Math.round(base*(1-a)+Color.red(color)*a),Math.round(base*(1-a)+Color.green(color)*a),Math.round(base*(1-a)+Color.blue(color)*a));}
        return lightTheme ? Color.rgb(190+Color.red(color)*65/255,190+Color.green(color)*65/255,190+Color.blue(color)*65/255) : Color.rgb(Color.red(color)*35/100, Color.green(color)*35/100, Color.blue(color)*35/100);
    }
    private void settingsKey(int key, boolean held) {
        if (key == 323) {
            if (settingsSection == 6 && menuEditAction >= 0) { menuEditAction=-1; settingsNotice=""; }
            else if (settingsSection == 5 && resetConfirm) { resetConfirm=false; settingsNotice=""; }
            else if (settingsSection == 0 && accentPicker) { accentPicker=false; settingsNotice=""; }
            else if (settingsSection == 1 && weatherEditing) { weatherEditing=false; }
            else if (settingsSection == 1 && weatherSettings) { weatherSettings=false; settingsNotice=""; }
            else if (settingsSection == 1 && facePreview) { facePreview = false; settingsNotice = ""; }
            else if (settingsSection != -1) settingsSection = -1;
            else menuPage = 1;
            return;
        }
        if (settingsSection == -1) {
            if (held) {
                settingsSection = settingsSelection == 5 ? 6 : settingsSelection == 6 ? 5 : settingsSelection; resetConfirm=false; menuEditSelection=0; menuEditAction=-1;
                accentColor(); accentSelection = accentIndex; settingsNotice = "";
                clockSelection = 0; weatherSettings=false; weatherEditing=false; facePreview = false; notificationSelection = 0; appearanceSelection=0; accentPicker=false; securitySelection=0; displaySelection=0;
            } else settingsSelection = (settingsSelection+1)%settingNames.length;
        } else if (settingsSection == 0) {
            if (!accentPicker) {
                if(!held) appearanceSelection=(appearanceSelection+1)%6;
                else if(appearanceSelection==0) saveThemeOption("light_theme",!lightTheme);
                else if(appearanceSelection==1) { accentPicker=true; accentSelection=accentIndex; }
                else if(appearanceSelection==2) saveThemeOption("hud_accent",!hudAccent);
                else if(appearanceSelection==3) saveThemeOption("softkey_accent",!softkeyAccent);
                else if(appearanceSelection==4) saveThemeOption("grid_menu",!gridMenu);
                else saveThemeOption("horizon_ui",!horizonUI);
                return;
            }
            if (!held) { accentSelection = (accentSelection+1)%accentColors.length; settingsNotice = ""; }
            else {
                try {
                    // Commit before reporting success; no system-wide settings are modified.
                    if (coverPreferences().edit().putInt("accent_index", accentSelection).commit()) {
                        accentIndex = accentSelection; preferencesLoaded = true;
                        settingsNotice = "Saved"; refreshThemeHud();
                        Log.i(TAG, "SETTINGS accent saved index="+accentIndex);
                    } else settingsNotice = "Save failed";
                } catch (Throwable t) { settingsNotice = "Save failed"; Log.w(TAG,"SETTINGS save failed",t); }
            }
        } else if (settingsSection == 1) {
            settingsNotice = "";
            if(weatherEditing) { weatherEditKey(held); return; }
            if(weatherSettings) {
                if(!held) weatherSettingsSelection=(weatherSettingsSelection+1)%2;
                else if(weatherSettingsSelection==0) {weatherDraft=weatherZip.matches("[0-9]{5}")?weatherZip:"00000";weatherDigit=0;weatherEditing=true;}
                else {try {boolean ok=coverPreferences().edit().putBoolean("weather_f",!weatherF).commit();if(ok)weatherF=!weatherF;settingsNotice=ok?"Saved":"Save failed";}catch(Exception e){settingsNotice="Save failed";}}
                return;
            }
            if (facePreview) {
                if (!held) faceSelection = (faceSelection+1)%faceNames.length;
                else {
                    try {
                        if (coverPreferences().edit().putInt("clock_face",faceSelection).commit()) {
                            clockFace = faceSelection; settingsNotice = "Saved"; facePreview = false;
                            Log.i(TAG,"SETTINGS clock face saved index="+clockFace);
                        } else settingsNotice = "Save failed";
                    } catch (Throwable t) { settingsNotice = "Save failed"; Log.w(TAG,"SETTINGS clock save failed",t); }
                }
            } else if (!held) clockSelection = (clockSelection+1)%clockOptions.length;
            else if (clockSelection == 0) { faceSelection = clockFace; facePreview = true; }
            else if(clockSelection==8) {weatherSettings=true;weatherSettingsSelection=0;}
            else if(clockSelection==9) saveThemeOption("music_lock_screen",!musicLockScreen);
            else saveClockOption();
        } else if (settingsSection == 2) {
            settingsNotice = "";
            if (!held) notificationSelection = (notificationSelection+1)%notificationOptions.length;
            else saveNotificationOption();
        } else if(settingsSection==3) {
            if(!held) { securitySelection=(securitySelection+1)%3; settingsNotice=""; }
            else if(securitySelection==0) saveThemeOption("hide_call_identity",!hideCallIdentity);
            else if(securitySelection==1) saveThemeOption("restrict_quick_settings",!restrictQuickSettings);
            else if(securitySelection==2) saveThemeOption("music_lock_deferred",!musicLockDeferred);
        } else if(settingsSection==4) {
            if(!held) { displaySelection=(displaySelection+1)%3; settingsNotice=""; }
            else if(displaySelection==0) changeExteriorDisplayTimeout();
            else if(displaySelection==1) changeDisplayDimming();
            else toggleMusicAwake();
        } else if(settingsSection==5) {
            if(held) {
                if(resetConfirm) { resetConfirm=false; resetCoverSettings(); }
                else { resetConfirm=true; settingsNotice=""; }
            }
        } else if(settingsSection==6) { menuEditorKey(held); }
        else settingsSection = -1;
    }
    // Independent exterior preference; no system-server hook.
    private static final String EXTERIOR_TIMEOUT = "x320_cover_exterior_timeout_ms";
    private static final int[] exteriorTimeoutChoices = {0,5000,10000,15000,20000,30000,60000,120000};
    private static boolean validExteriorTimeout(int value) {
        for(int choice:exteriorTimeoutChoices) if(choice==value) return true;
        return false;
    }
    private android.content.ContentResolver displayResolver() throws Exception {
        Context ctx=(Context)hudField(navRoot!=null?navRoot:notificationRoot,"mContext");
        if(ctx==null) throw new IllegalStateException("Display context unavailable");
        return ctx.getContentResolver();
    }
    private int readExteriorTimeout() {
        try {
            int v=android.provider.Settings.Global.getInt(displayResolver(),EXTERIOR_TIMEOUT,0);
            return validExteriorTimeout(v)?v:0;
        } catch(Throwable t) { return -1; }
    }
    private int nextExteriorTimeout(int current) {
        for(int i=0;i<exteriorTimeoutChoices.length;i++) if(exteriorTimeoutChoices[i]==current)
            return exteriorTimeoutChoices[(i+1)%exteriorTimeoutChoices.length];
        return 0;
    }
    private String timeoutLabel(int millis) {
        return millis<0?"N/A":millis==0?"Native":(millis/1000)+" sec";
    }
    private void changeExteriorDisplayTimeout() {
        if(menuPage!=6 || settingsSection!=4 || !navigationAllowed()) return;
        try {
            int current=readExteriorTimeout();
            if(!localTimeoutReady || current<0) { settingsNotice="Unavailable"; return; }
            int requested=nextExteriorTimeout(current);
            boolean ok=android.provider.Settings.Global.putInt(displayResolver(),EXTERIOR_TIMEOUT,requested);
            int actual=readExteriorTimeout();
            settingsNotice=ok && actual==requested ? "Saved" : "Not changed";
            Log.i(TAG,"DISPLAY exterior preference requested="+requested+" actual="+actual+" accepted="+ok);
            localDisplayActivity();
        } catch(Throwable t) { settingsNotice="Unavailable"; Log.w(TAG,"DISPLAY preference write failed",t); }
    }
    private volatile int displayDimming=100;
    private void changeDisplayDimming() {
        if(menuPage!=6 || settingsSection!=4 || !navigationAllowed()) return;
        loadCoverPreferences();
        int next=displayDimming==100?25:displayDimming+25;
        try {
            if(coverPreferences().edit().putInt("display_dimming",next).commit()) {
                displayDimming=next;
                settingsNotice="Saved";
                refreshThemeHud();
                Log.i(TAG,"DISPLAY software dimming="+next);
            } else settingsNotice="Save failed";
        } catch(Throwable t) { settingsNotice="Save failed"; Log.w(TAG,"DISPLAY dimming save failed",t); }
    }
    // Last before-hook, first after-hook: never dim a cached source bitmap.
    private void installSoftwareDimming(ClassLoader loader) {
        try {
            Class<?> root=Class.forName("com.android.systemui.externaldisplay.RootView",false,loader);
            XposedBridge.hookAllMethods(root,"updateDisplay",new XC_MethodHook(XC_MethodHook.PRIORITY_LOWEST-100) {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if(p.args.length!=2 || !(p.args[0] instanceof Bitmap)) return;
                        Bitmap source=(Bitmap)p.args[0];
                        if(source.getWidth()!=128 || !(Integer.valueOf(0).equals(p.args[1]) && source.getHeight()==20
                            || Integer.valueOf(1).equals(p.args[1]) && source.getHeight()==140)) return;
                        loadCoverPreferences();
                        int level=displayDimming;
                        if(level==100) return;
                        Bitmap output=source.copy(Bitmap.Config.ARGB_8888,true);
                        if(output==null) return;
                        new Canvas(output).drawColor(Color.argb(Math.round(255*(100-level)/100f),0,0,0));
                        p.setObjectExtra("x320.dim.original",source);
                        p.args[0]=output;
                    } catch(Throwable t) { once("display:dim:error","DISPLAY software dimming failed: "+t); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object original=p.getObjectExtra("x320.dim.original");
                    if(original instanceof Bitmap) p.args[0]=original;
                }
            });
            Log.i(TAG,"DISPLAY software dimming hook installed");
        } catch(Throwable t) { Log.w(TAG,"DISPLAY software dimming unavailable",t); }
    }

    private int displaySelection;
    private static final String MUSIC_AWAKE = "x320_cover_music_awake";
    private boolean musicAwakeEnabled() {
        try { return android.provider.Settings.Global.getInt(displayResolver(), MUSIC_AWAKE,0)==1; }
        catch(Throwable t) { return false; }
    }
    private void toggleMusicAwake() {
        if(menuPage!=6 || settingsSection!=4 || !navigationAllowed()) return;
        try {
            boolean next=!musicAwakeEnabled();
            boolean ok=android.provider.Settings.Global.putInt(displayResolver(),MUSIC_AWAKE,next?1:0);
            settingsNotice=ok && musicAwakeEnabled()==next?"Saved":"Not changed";
            localDisplayActivity();
        } catch(Throwable t) { settingsNotice="Unavailable"; Log.w(TAG,"DISPLAY music preference failed",t); }
    }
    // Reset only our own settings. No native Android or Sonim preferences are cleared.
    private void resetCoverSettings() {
        if(menuPage!=6 || settingsSection!=5 || !navigationAllowed()) return;
        boolean localOk=false, timeoutOk=false, musicOk=false;
        try {
            localOk=coverPreferences().edit().clear().commit();
        } catch(Throwable t) { Log.w(TAG,"SETTINGS reset private preferences failed",t); }
        // Reload even if a commit failed: the in-memory preferences may have changed.
        invalidateWeatherCache();
        preferencesLoaded=false;
        loadCoverPreferences();
        try {
            timeoutOk=android.provider.Settings.Global.putInt(displayResolver(),EXTERIOR_TIMEOUT,0)
                && readExteriorTimeout()==0;
        } catch(Throwable t) { Log.w(TAG,"SETTINGS reset timeout failed",t); }
        try {
            musicOk=android.provider.Settings.Global.putInt(displayResolver(),MUSIC_AWAKE,0)
                && android.provider.Settings.Global.getInt(displayResolver(),MUSIC_AWAKE,-1)==0;
        } catch(Throwable t) { Log.w(TAG,"SETTINGS reset music wake failed",t); }
        clearPopup();
        localDisplayActivity();
        refreshThemeHud();
        settingsNotice=localOk && preferencesLoaded && timeoutOk && musicOk ? "Defaults restored" : "Reset incomplete";
        Log.i(TAG,"SETTINGS reset private="+localOk+" timeout="+timeoutOk+" music="+musicOk);
    }
    private void drawDisplaySettings(Canvas c,Paint p) {
        int current=readExteriorTimeout();
        String[] labels={"Screen timeout","Brightness","Keep music screen on"};
        loadCoverPreferences();
        String[] values={timeoutLabel(current),displayDimming+"%",musicAwakeEnabled()?"On":"Off"};
        drawPreferenceRows(c,p,labels,values,displaySelection);
        if(displaySelection==1)horizon.text(c,p,"Software dimming",6,108,9,themeMuted(),false,Paint.Align.LEFT,116);
    }

    // Main-looper controller. Extend only an already-lit exterior session.
    private Object localTimeoutRoot;
    private long localTimeoutActivity, localLastRenewal;
    private boolean localTimeoutRequested, localTimeoutReady;
    private boolean localMusicKeepingAwake;
    private volatile boolean localSessionPlaying;
    private long localSessionPollAt = -10000L;
    // Playback detection is independent of navRoot; keep-awake is scoped to the Music page.
    private boolean displayMusicPlaying(Context ctx, boolean audioActive, long now) {
        if (now - localSessionPollAt >= 1000L) {
            localSessionPollAt = now;
            localSessionPlaying = false;
            try {
                MediaSessionManager manager = ctx.getSystemService(MediaSessionManager.class);
                if (manager != null) for (MediaController ctl : manager.getActiveSessions(null)) {
                    PlaybackState state = ctl.getPlaybackState();
                    if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                        localSessionPlaying = true;
                        break;
                    }
                }
            } catch (Throwable t) { once("display:music:session", "DISPLAY music session unavailable; using audio state: " + t); }
        }
        return audioActive || localSessionPlaying;
    }
    private void localDisplayActivity() {
        localTimeoutActivity=SystemClock.uptimeMillis();
        localTimeoutRequested=false;
    }
    private void localDisplayEvent(Object root, boolean on) {
        if(liveHandler==null) return;
        liveHandler.post(() -> {
            if(root!=notificationRoot) return;
            if(!on){lockedAlerts=false;alertDetail=false;alertActionKey=null;}
            if(on && localTimeoutRoot!=root){themeHudPending=true;themeHudRetries=3;liveHandler.removeCallbacks(themeHudRetry);liveHandler.postDelayed(themeHudRetry,100L);}
            // Repeated ON callbacks must not reset the independent deadline.
            if(on && localTimeoutRoot==root) return;
            liveHandler.removeCallbacks(localDisplayTick);
            localTimeoutRoot=on?root:null;
            localMusicKeepingAwake=false;
            localSessionPollAt=-10000L;
            localSessionPlaying=false;
            localDisplayActivity();
            localLastRenewal=localTimeoutActivity;
            if(on) liveHandler.postDelayed(localDisplayTick,250L);
        });
    }
    private final Runnable localDisplayTick=new Runnable() {
        @Override public void run() {
            Object root=localTimeoutRoot;
            if(!localTimeoutReady || root==null || root!=notificationRoot) return;
            try {
                if(!displayOnField.getBoolean(root)) { localTimeoutRoot=null; return; }
                long now=SystemClock.uptimeMillis();
                int timeout=readExteriorTimeout();
                if(screenIdField.getInt(root)!=1 || !popupStateAllowed(root)
                    || popupUntil>0 || (rightHoldStart>=0 && now-rightHoldStart<10000L)) {
                    localDisplayActivity(); return;
                }
                Context ctx=(Context)hudField(root,"mContext");
                android.os.PowerManager power=ctx.getSystemService(android.os.PowerManager.class);
                android.media.AudioManager audio=ctx.getSystemService(android.media.AudioManager.class);
                if(power==null || power.isInteractive() || audio==null || actualCallStatus(root)!=CALL_IDLE) {
                    localDisplayActivity(); return;
                }
                boolean music=audio.isMusicActive();
                boolean keepMusic=menuPage==3 && musicAwakeEnabled() && displayMusicPlaying(ctx,music,now);
                boolean musicStarted=keepMusic && !localMusicKeepingAwake;
                if(keepMusic!=localMusicKeepingAwake) {
                    localMusicKeepingAwake=keepMusic;
                    localDisplayActivity();
                    Log.i(TAG,"DISPLAY music keep-awake="+keepMusic+" audio="+music
                        +" session="+localSessionPlaying+" page="+menuPage);
                }
                if(music && !keepMusic) { localDisplayActivity(); return; }
                if(keepMusic) localDisplayActivity();
                if(localTimeoutRequested) return;
                if(!keepMusic && (timeout<=0 || timeout==20000)) { localDisplayActivity(); return; }
                if(!keepMusic && now-localTimeoutActivity>=timeout) {
                    Object ext=hudField(root,"mExternalDisplay");
                    Method set=ext.getClass().getMethod("setDisplayState",int.class);
                    localTimeoutRequested=true;
                    Object result=set.invoke(ext,0);
                    Log.i(TAG,"DISPLAY local sleep after="+(now-localTimeoutActivity)+" requested="+timeout+" result="+result);
                    return;
                }
                if((keepMusic || timeout>20000)
                        && (musicStarted || now-localLastRenewal >= (keepMusic ? 2000L : 8000L))
                        && displayOnField.getBoolean(root)) {
                    // Firmware's PhoneWindowManager receiver reschedules its native timeout.
                    // Never send from an observed OFF state; native lock is not overridden.
                    localLastRenewal=now;
                    ctx.sendBroadcast(new android.content.Intent("com.sublcd.notify").setPackage("android"));
                    Log.i(TAG,"DISPLAY native renewal requested music="+keepMusic+" timeout="+timeout);
                }
            } catch(Throwable t) {
                localTimeoutRequested=true;
                once("display:local:error","DISPLAY local timeout failed; native retained: "+t);
            } finally {
                if(localTimeoutRoot==root) liveHandler.postDelayed(this,250L);
            }
        }
    };
    private void installLocalDisplayTimeout(ClassLoader loader) {
        if(liveHandler==null) return;
        try {
            Class<?> cb=Class.forName("com.android.systemui.externaldisplay.RootView$1",false,loader);
            XposedBridge.hookAllMethods(cb,"onDisplayStateChanged",new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object root=hudField(p.thisObject,"this$0");
                        localDisplayEvent(root,displayOnField.getBoolean(root));
                    } catch(Throwable t) { once("display:callback:error","DISPLAY callback unavailable: "+t); }
                }
            });
            Class<?> esc=Class.forName("com.android.systemui.externaldisplay.RootView$ESC",false,loader);
            XposedBridge.hookAllMethods(esc,"softkeyClicked",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length>0 && p.args[0] instanceof android.view.KeyEvent)
                        liveHandler.post(() -> localDisplayActivity());
                }
            });
            localTimeoutReady=true;
            Log.i(TAG,"DISPLAY local controller installed");
            XposedBridge.log("Orbit DISPLAY local controller installed");
        } catch(Throwable t) { Log.w(TAG,"DISPLAY local controller unavailable",t); }
    }

    // Native exterior button lock only. Do not intercept immediate locks or unlocks.
    private boolean deferMusicLock(Object content) {
        try {
            loadCoverPreferences();
            Object root=navRoot;
            if(!musicLockDeferred || menuPage!=3 || root==null || root!=notificationRoot
                    || !navigationAllowedFor(root) || contentField.get(root)!=content
                    || !musicAwakeEnabled() || actualCallStatus(root)!=CALL_IDLE) return false;
            Context ctx=(Context)hudField(root,"mContext");
            android.os.PowerManager power=ctx.getSystemService(android.os.PowerManager.class);
            android.media.AudioManager audio=ctx.getSystemService(android.media.AudioManager.class);
            // The display controller's cached session state is read-only here.
            return power!=null && !power.isInteractive() && audio!=null
                && (audio.isMusicActive() || localSessionPlaying);
        } catch(Throwable t) { return false; }
    }

    private void installExteriorAutoLock(ClassLoader loader) {
        try {
            Class<?> content=Class.forName("com.android.systemui.externaldisplay.ContentView",false,loader);
            Class<?> timeout=Class.forName("com.android.systemui.externaldisplay.ContentView$TimeoutHandler",false,loader);
            XposedBridge.hookAllMethods(content,"notifyExtLockState",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if(p.args.length!=2 || !Integer.valueOf(20000).equals(p.args[0])
                            || !Boolean.TRUE.equals(p.args[1])) return;
                    int sharedTimeout=readExteriorTimeout();
                    // Native or unavailable preference: retain the original 20-second lock.
                    if(sharedTimeout>0 && sharedTimeout!=20000) {
                        p.args[0]=sharedTimeout;
                        Log.i(TAG,"AUTOLOCK shared display delay 20000 -> "+sharedTimeout);
                    }
                }
            });
            XposedBridge.hookAllMethods(timeout,"handleMessage",new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if(p.args.length!=1 || !(p.args[0] instanceof android.os.Message)
                                || !(p.thisObject instanceof android.os.Handler)) return;
                        android.os.Message msg=(android.os.Message)p.args[0];
                        if(msg.what!=110 || !msg.getData().getBoolean("extlocked_state",false)) return;
                        Object owner=hudField(p.thisObject,"this$0");
                        if(owner==null || hudField(owner,"mTimeoutHandler")!=p.thisObject || !deferMusicLock(owner)) return;
                        android.os.Handler handler=(android.os.Handler)p.thisObject;
                        // Requeue the native lock event, not a synthetic unlock. Recheck in 2s.
                        android.os.Message retry=android.os.Message.obtain(msg);
                        if(handler.sendMessageDelayed(retry,2000L)) {
                            p.setResult(null);
                            once("autolock:music","AUTOLOCK native lock deferred on Music page");
                        }
                    } catch(Throwable t) { once("autolock:error","AUTOLOCK native behavior retained: "+t); }
                }
            });
            Log.i(TAG,"AUTOLOCK exterior scheduler hooks installed");
        } catch(Throwable t) { Log.w(TAG,"AUTOLOCK native scheduler unavailable",t); }
    }

    private void saveNotificationOption() {
        try {
            android.content.SharedPreferences.Editor e = coverPreferences().edit();
            switch(notificationSelection) {
                case 0: e.putBoolean("notification_popups",!notificationPopups); break;
                case 1: int i=0; while(i<notificationDurations.length-1 && notificationDurations[i]!=notificationDuration) i++;
                    e.putInt("notification_duration",notificationDurations[(i+1)%notificationDurations.length]); break;
                case 2: e.putBoolean("notification_wake",!notificationWake); break;
                case 3: e.putBoolean("notification_icons",!notificationIcons); break;
                case 4: e.putBoolean("notification_count",!notificationCount); break;
                case 5: e.putInt("notification_privacy",(notificationPrivacy+1)%3); break;
                case 6: e.putBoolean("notification_progress",!notificationProgress); break;
            }
            if(e.commit()) {
                preferencesLoaded=false; loadCoverPreferences();
                if(!notificationPopups) clearPopup();
                settingsNotice="Saved";
                Log.i(TAG,"SETTINGS notification option saved index="+notificationSelection);
            } else settingsNotice="Save failed";
        } catch(Throwable t) { settingsNotice="Save failed"; Log.w(TAG,"SETTINGS notification save failed",t); }
    }
    private void saveClockOption() {
        if(clockSelection>=6) {
            try {
                int next=(clockWidget+1)%clockWidgets.length;
                boolean ok=clockSelection==6 ? coverPreferences().edit().putInt("clock_widget",next).commit()
                    : coverPreferences().edit().putBoolean("widget_auto_hide",!widgetAutoHide).commit();
                if(ok) { if(clockSelection==6)clockWidget=next; else widgetAutoHide=!widgetAutoHide; }
                settingsNotice=ok?"Saved":"Save failed";
            } catch(Throwable t) { settingsNotice="Save failed"; Log.w(TAG,"WIDGET preference failed",t); }
            return;
        }
        String[] keys = {"", "clock_accent", "seconds_accent", "clock_hide_seconds", "clock_24hour", "clock_hide_date"};
        boolean[] values = {false, clockAccent, secondsAccent, hideSeconds, clock24Hour, hideDate};
        boolean value = !values[clockSelection];
        try {
            if (!coverPreferences().edit().putBoolean(keys[clockSelection],value).commit()) { settingsNotice = "Save failed"; return; }
            switch(clockSelection) {
                case 1: clockAccent = value; break;
                case 2: secondsAccent = value; break;
                case 3: hideSeconds = value; break;
                case 4: clock24Hour = value; break;
                case 5: hideDate = value; break;
            }
            settingsNotice = "Saved";
        } catch(Throwable t) { settingsNotice = "Save failed"; Log.w(TAG,"SETTINGS clock option save failed",t); }
    }
    private void drawSettings(Canvas c, Paint p) {
        int accent = accentColor();
        if (settingsSection == -1) {
            if(gridMenu){unifiedGrid(c,settingNames,null,null,settingsSelection);return;}
            int first=settingsSelection/6*6;
            for(int i=first;i<Math.min(first+6,settingNames.length);i++){float y=18+(i-first)*16;boolean sel=i==settingsSelection;horizonRow(c,p,4,y,124,y+14,sel,4);p.setColor(sel?accentColor():themeMuted());unifiedGlyph(c,p,unifiedPreferenceGlyph(settingNames[i]),13,y+7,1);horizon.text(c,p,settingNames[i],24,y+10,10,sel?accentColor():themeInk(),false,Paint.Align.LEFT,90);horizon.text(c,p,"›",120,y+10,10,themeMuted(),false,Paint.Align.RIGHT,8);}pageIndicator(c,settingsSelection,settingNames.length,6);
        } else if (settingsSection == 0) {
            if(!accentPicker) {
                drawPreferenceRows(c,p,new String[]{"Theme","Accent color","Status bar color","Button label color","Menu layout","Interface style"},new String[]{lightTheme?"Light":"Dark",accentNames[accentIndex],hudAccent?"Accent":"Theme",softkeyAccent?"Accent":"Theme",gridMenu?"Grid":"List",horizonUI?"Eclipse":"Classic"},appearanceSelection);
                return;
            }
            if(gridMenu){String[] vals=new String[accentNames.length];int[] ids=new int[accentNames.length];java.util.Arrays.fill(ids,11);for(int i=0;i<vals.length;i++)vals[i]=i==accentIndex?"Selected":"";unifiedGrid(c,accentNames,vals,ids,accentSelection);return;}
            int first=accentSelection/6*6;
            for(int i=first;i<Math.min(first+6,accentNames.length);i++){float y=18+(i-first)*16;boolean sel=i==accentSelection;horizonRow(c,p,4,y,124,y+14,sel,4);p.setColor(accentColors[i]);c.drawCircle(13,y+7,4,p);horizon.text(c,p,accentNames[i],24,y+10,10,sel?accentColor():themeInk(),false,Paint.Align.LEFT,78);if(i==accentIndex)horizon.text(c,p,"Set",121,y+10,8,themeMuted(),false,Paint.Align.RIGHT,23);}pageIndicator(c,accentSelection,accentNames.length,6);
        } else if (settingsSection == 1) {
            if (facePreview) {
                p.setColor(accent); p.setTextSize(10); p.setTextAlign(Paint.Align.CENTER);
                c.drawText(faceNames[faceSelection] + "  " + (faceSelection+1) + "/6",64,26,p);
                int saved = c.save();
                try {
                    c.translate(20,28); c.scale(0.6875f,0.6875f);
                    c.clipRect(0,0,128,120);
                    renderClockFace(c,faceSelection);
                } finally { c.restoreToCount(saved); }
                p.setColor(themeMuted()); p.setTextSize(9);
                if(!settingsNotice.isEmpty()) c.drawText(settingsNotice,64,117,p);
                p.setTextAlign(Paint.Align.LEFT);
            } else if(weatherEditing) { drawWeatherEditor(c,p); } else if(weatherSettings) {
                drawPreferenceRows(c,p,new String[]{"Weather location","Temperature units"},new String[]{weatherZip.isEmpty()?"Set ZIP":weatherZip,weatherF?"°F":"°C"},weatherSettingsSelection);
            } else {
                String[] values = {faceNames[clockFace],clockAccent?"Accent":"Theme",secondsAccent?"Accent":"Theme",hideSeconds?"Off":"On",clock24Hour?"24h":"12h",hideDate?"Off":"On",clockWidgets[clockWidget],widgetAutoHide?"On":"Off","Open",musicLockScreen?"On":"Off"};
                drawPreferenceRows(c,p,clockOptions,values,clockSelection);
            }
        } else if (settingsSection == 2) {
            String[] values = {notificationPopups?"On":"Off",notificationDuration+" sec",notificationWake?"On":"Off",notificationIcons?"On":"Off",notificationCount?"On":"Off",notificationPrivacy==0?"Hidden":notificationPrivacy==1?"App only":"Details",notificationProgress?"On":"Off"};
            drawPreferenceRows(c,p,notificationOptions,values,notificationSelection);
        } else if(settingsSection==3) {
            drawPreferenceRows(c,p,new String[]{"Caller ID","Lock controls","Keep music unlocked"},new String[]{hideCallIdentity?"Hidden":"Shown",restrictQuickSettings?"On":"Off",musicLockDeferred?"On":"Off"},securitySelection);
            if(securitySelection==2)horizon.text(c,p,"Requires music screen on",6,108,8,themeMuted(),false,Paint.Align.LEFT,116);
        } else if(settingsSection==4) {
            drawDisplaySettings(c,p);
        } else if (settingsSection == 5) {
            p.setColor(themeInk());
            if(resetConfirm) {
                p.setTextSize(12); c.drawText("Restore defaults?",6,38,p);
                p.setTextSize(10); c.drawText("Orbit settings only",6,56,p);
                p.setColor(themeMuted()); c.drawText("Hold to confirm",6,75,p);
            } else {
                c.drawText("Orbit",6,35,p);
                c.drawText("Version 1.0",6,51,p);
                c.drawText("Sonim XP3plus 5G",6,67,p);
                p.setColor(themeMuted()); p.setTextSize(10);
                c.drawText("Made by Noah",6,81,p);
                p.setColor(accentShade()); c.drawRoundRect(4,88,124,104,3,3,p);
                p.setColor(accentColor()); p.setTextSize(10); c.drawText("Restore defaults",9,99,p);
                p.setColor(themeMuted()); p.setTextSize(9);
                if(!settingsNotice.isEmpty()) c.drawText(settingsNotice,6,115,p);
            }
        } else if(settingsSection==6) { drawMenuEditor(c,p);
        } else {
            p.setColor(themeMuted()); c.drawText("Coming soon",6,43,p);
        }
    }

    private boolean navigationAllowedFor(Object root) {
        try {
            if (!navigationReady || root == null || !displayOnField.getBoolean(root)
                    || screenIdField.getInt(root) != 1 || lockField.getBoolean(root)) return false;
            Object content = contentField.get(root);
            return content != null && !contentLockField.getBoolean(content)
                && !unlockHintField.getBoolean(content);
        } catch (Throwable t) { return false; }
    }

    private boolean navigationAllowed() { return navigationAllowedFor(navRoot); }

    private final Set<Integer> capturedKeys = new HashSet<>();

    private void installNavigation(ClassLoader loader) {
        try {
            Class<?> root = Class.forName("com.android.systemui.externaldisplay.RootView", false, loader);
            Class<?> content = Class.forName("com.android.systemui.externaldisplay.ContentView", false, loader);
            Class<?> idle = Class.forName("com.android.systemui.externaldisplay.IdleState", false, loader);
            lockField = root.getDeclaredField("mExtLockState");
            contentField = root.getDeclaredField("mContentView");
            unlockHintField = content.getDeclaredField("mShowingUnlockHint");
            contentLockField = content.getDeclaredField("mExtLockState");
            for (Field f : new Field[]{lockField, contentField, unlockHintField, contentLockField}) f.setAccessible(true);
            XposedBridge.hookAllMethods(idle, "softKeyClicked", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.args[0] instanceof android.view.KeyEvent)) return;
                        android.view.KeyEvent e = (android.view.KeyEvent) param.args[0];
                        final int key = e.getKeyCode();
                        if (key != 323 && key != 324) return; // Leave system volume keys alone.
                        final Object rootAtPress = navRoot;
                        boolean allowed = navigationAllowedFor(rootAtPress);
                        Log.i(TAG, "NAV key=" + key + " action=" + e.getAction() + " allowed=" + allowed + " page=" + menuPage);
                        synchronized (capturedKeys) {
                            if (e.getAction() == android.view.KeyEvent.ACTION_DOWN) {
                                if (!allowed) return;
                                capturedKeys.add(key);
                                param.setResult(null);
                                return;
                            }
                            if (e.getAction() != android.view.KeyEvent.ACTION_UP || !capturedKeys.remove(key)) return;
                            param.setResult(null);
                        }
                        if (!allowed || e.isCanceled()) return;
                        final boolean held = e.getEventTime() - e.getDownTime() >= 500L;
                        liveHandler.post(() -> {
                            if (navRoot != rootAtPress || !navigationAllowed() || !canTick()) return;
                            if (menuPage == 6) {
                                settingsKey(key, held);
                            } else if (menuPage == 2) {
                                alertKey(key,held);
                            } else if (menuPage == 3 && key == 324) {
                                if (held) performMusicAction();
                                else musicSelection = (musicSelection + 1) % 3;
                            } else if (menuPage == 4 && key == 324) {
                                if (held) performQuickAction();
                                else { quickSelection = (quickSelection + 1) % quickNames.length; quickNoticeUntil = 0; }
                            } else if ((menuPage == 5 || menuPage == 7) && callDetail) {
                                handleCallDetailKey(key, held);
                            } else if ((menuPage == 5 || menuPage == 7) && key == 324) {
                                if (menuPage==7 && !callIdentityAllowed()) { clearCallbackConfirmation(); callDetail=false; }
                                else if (!recentCalls.isEmpty()) {
                                    if (held) { callDetail = true; clearCallbackConfirmation(); callbackNotice = ""; }
                                    else callSelection = (callSelection + 1) % recentCalls.size();
                                } else if (held) { if(menuPage==7) loadContacts(); else loadRecentCalls(); }
                            } else if(menuPage==8) {if(key==323)menuPage=0;else if(held)weatherRequest(true);}
                            else if (key == 323) {
                                if (menuPage == 0) { menuPage = 1; selection = 0; }
                                else if (menuPage == 1) { menuPage = 0; clearCallbackConfirmation(); }
                                else menuPage = 1;
                            } else if (key == 324) {
                                if (menuPage == 0) {
                                    if(clockWidget==1 && alertListAllowed()) {menuPage=3; musicSelection=1; musicPollAt=-10000L;}
                                    else if(clockWidget==3 && alertListAllowed()) {menuPage=8;weatherRequest(false);}
                                    else {menuPage=2; refreshActiveAlerts(); alertSelection=0; alertDetail=false;alertActionKey=null;}
                                }
                                else if (menuPage == 1) {
                                    if (held) { menuPage = visibleMenu()[Math.min(selection,visibleMenu().length-1)]; alertSelection = 0; alertDetail = false; musicSelection = 1; quickSelection = 0; quickNoticeUntil = 0; if(menuPage==2) refreshActiveAlerts(); if (menuPage == 5) loadRecentCalls(); if(menuPage==7) loadContacts(); if (menuPage == 6) { settingsSection = -1; settingsSelection = 0; resetConfirm=false; } }
                                    else selection = (selection + 1) % visibleMenu().length;
                                } else { menuPage = 0; clearCallbackConfirmation(); }
                            }
                            Log.i(TAG, "NAV page=" + menuPage + " selection=" + selection);
                            submitNavigation();
                        });
                    } catch (Throwable t) { Log.w(TAG, "NAV softkey failed", t); }
                }
            });
            navigationReady = true;
            Log.i(TAG, "NAV v0.6.3 softkey fallback hooks installed");
        } catch (Throwable t) { Log.w(TAG, "NAV setup failed; stock keys retained", t); }
    }

    private void submitNavigation() {
        if (!navigationAllowed() || syntheticUpdate) return;
        try {
            Bitmap next = liveFrame.copy(Bitmap.Config.ARGB_8888, true);
            if (next == null) return;
            Canvas frameCanvas = new Canvas(next);
            drawNavigationFrame(frameCanvas);
            drawPopup(frameCanvas, liveRoot);
            syntheticUpdate = true;
            updateMethod.invoke(liveRoot, next, 1);
        } catch (Throwable t) { menuPage = 0; clearCallbackConfirmation(); Log.w(TAG, "NAV draw failed", t); }
        finally { syntheticUpdate = false; scheduleLive(); }
    }

    private void drawNavigationFrame(Canvas c) {
        if (!navigationAllowed()) { menuPage = 0; clearCallbackConfirmation(); drawClock(c); return; }
        if(lockedAlerts){lockedAlerts=false;alertDetail=false;alertActionKey=null;}
        if (menuPage == 0) drawHomeClock(c);
        else {
            c.drawColor(themeBg());
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(themeInk()); p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(13);
            String navTitle=menuPage==8 ? "Weather" : menuPage == 1 ? "Menu" : menuPage == 6 && settingsSection >= 0 ?
                (settingsSection == 0 && accentPicker ? "Accent color" : settingsSection == 1 && facePreview ? "Clock preview" : settingsSection == 1 && weatherEditing ? "Weather location" : settingsSection == 1 && weatherSettings ? "Weather settings" : settingNames[settingsSection == 5 ? 6 : settingsSection == 6 ? 5 : settingsSection]) : menuItems[menuPage - 2];
            boolean pagedTitle=menuPage==2&&!alertDetail&&visibleAlerts().size()>(gridMenu?6:3)|| (menuPage==5||menuPage==7)&&!callDetail&&recentCalls.size()>(gridMenu?6:3)||menuPage==6&&(settingsSection==-1||settingsSection==0&&accentPicker||settingsSection==1&&!facePreview&&!weatherEditing&&!weatherSettings||settingsSection==2);
            horizon.text(c,p,navTitle,6,14,13,themeInk(),true,Paint.Align.LEFT,pagedTitle?86:116);
            if (menuPage == 6 && !horizonUI && settingsSection==5) { p.setColor(themeInk()); drawMenuGlyph(c,p,6,116,9); }
            p.setTypeface(Typeface.DEFAULT); p.setTextSize(11);
            if (menuPage == 1) {
                int[] visible=visibleMenu(); selection=Math.min(selection,visible.length-1);
                if(gridMenu){String[] labels=new String[visible.length];String[] shortNames={"Alerts","Music","Controls","Calls","Settings","Contacts"};for(int i=0;i<visible.length;i++)labels[i]=shortNames[visible[i]-2];unifiedGrid(c,labels,null,visible,selection);}
                else if(horizonUI) horizon.menu(c,visible,false);
                else for (int i = 0; i < visible.length; i++) {
                    float y = 20 + i * 16;
                    horizonRow(c,p,4,y,124,y+15,i==selection,4);
                    p.setColor(i == selection ? accentColor() : themeMuted());
                    drawMenuGlyph(c,p,visible[i],13,y+7.5f);
                    p.setColor(i == selection ? accentColor() : themeInk());
                    c.drawText(fitAlertText(menuItems[visible[i]-2],p,99),24,y+11.5f,p);
                }
            } else if (menuPage == 2) {
                drawAlertList(c, p);
            } else if (menuPage == 3) {
                drawMusic(c, p);
            } else if (menuPage == 4) {
                drawQuickSettings(c, p);
            } else if (menuPage == 5 || menuPage == 7) {
                if(menuPage==7) drawContacts(c,p); else drawRecentCalls(c, p);
            } else if(menuPage==8) {drawWeatherDetails(c,p);
            } else if (menuPage == 6) {
                drawSettings(c, p);
            } else {
                c.drawText("Coming soon", 6, 40, p);
            }
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(themeBg()); c.drawRect(0, 120, 128, 140, p);
        p.setColor(horizonUI?(isLight()?0xffdddddd:0xff303030):themeSurface()); c.drawLine(4, 120, 124, 120, p);
        p.setColor(softkeyInk()); p.setTextSize(horizonUI?9:11); p.setTypeface(horizonUI?Typeface.DEFAULT:Typeface.DEFAULT_BOLD);
        c.drawText(menuPage == 0 ? "Menu" : (menuPage==6 && settingsSection==5 && resetConfirm || (menuPage==5 || menuPage==7) && callbackConfirmActive()) ? "Cancel" : "Back", 5, 134, p);
        p.setTextAlign(Paint.Align.RIGHT);
        String right = menuPage == 0
            ? (clockWidget==3 && alertListAllowed() ? "Weather" : clockWidget==1 && alertListAllowed() ? "Music" : notificationCount && alertListAllowed() && !visibleAlerts().isEmpty() ? "Alerts " + visibleAlerts().size() : "Alerts")
            : menuPage==8 ? "Hold Refresh" : menuPage==6 && settingsSection==1 && weatherEditing ? (weatherDigit==4?"+1 / Hold save":"+1 / Hold next") : menuPage == 1 ? "Next / Hold"
            : menuPage == 2 ? (alertDetail&&!alertDismissMenu?"Page / Hold":"Next / Hold") : menuPage == 3 ? "Next / Hold" : menuPage == 4 ? "Next / Hold" : (menuPage == 5 || menuPage == 7) ? (callDetail ? callbackSoftkeyLabel() : "Next / Hold") : menuPage == 6 ? (settingsSection != 5 ? "Next / Hold" : "Hold Restore") : "Home";
        if(horizonUI){String left=menuPage == 0 ? "Menu" : (menuPage==6 && settingsSection==5 && resetConfirm || (menuPage==5 || menuPage==7) && callbackConfirmActive()) ? "Cancel" : "Back";horizon.softkeys(c,left,right);return;}
        if(horizonUI && softkeyAccent)p.setColor(accentColor());
        c.drawText(right, 123, 134, p);
    }

    private void drawGridMenu(Canvas c, Paint p, int[] visible) {
        String[] labels={"Alerts","Music","Controls","Calls","Settings","Contacts"};
        for(int i=0;i<visible.length;i++) {
            float x=4+(i%2)*61, y=20+(i/2)*32;
            if(i==visible.length-1 && visible.length%2==1) x=35;
            boolean selected=i==selection;
            p.setColor(selected?accentShade():themeSurface());
            c.drawRoundRect(x,y,x+59,y+29,horizonUI?3:6,horizonUI?3:6,p);
            if(selected && horizonUI){p.setColor(accentColor());c.drawRect(x,y+27.5f,x+59,y+29,p);}
            else if(selected) {
                p.setColor(accentColor()); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1);
                c.drawRoundRect(x+.5f,y+.5f,x+58.5f,y+28.5f,6,6,p); p.setStyle(Paint.Style.FILL);
            }
            p.setColor(selected?accentColor():themeMuted());
            drawMenuGlyph(c,p,visible[i],x+29.5f,y+9);
            p.setColor(horizonUI&&selected?accentColor():themeInk()); p.setTextSize(horizonUI?9:10); p.setTextAlign(Paint.Align.CENTER);
            c.drawText(labels[visible[i]-2],x+29.5f,y+25,p);
            p.setTextAlign(Paint.Align.LEFT);
        }
    }

    private void drawMenuGlyph(Canvas c, Paint p, int id, float x, float y) {
        int save = c.save(); c.translate(x,y);
        Paint q = new Paint(p); q.setStrokeWidth(1.25f); q.setStrokeCap(Paint.Cap.ROUND);
        q.setStrokeJoin(Paint.Join.ROUND); q.setStyle(Paint.Style.STROKE);
        android.graphics.Path path = new android.graphics.Path();
        switch(id) {
            case 2: // Bell
                path.moveTo(-5,3); path.lineTo(-3.5f,1); path.lineTo(-3.5f,-2);
                path.cubicTo(-3.5f,-7,3.5f,-7,3.5f,-2); path.lineTo(3.5f,1);
                path.lineTo(5,3); path.close(); c.drawPath(path,q); c.drawLine(-1,5,1,5,q); break;
            case 3: // Music
                c.drawLine(-2,3,-2,-5,q); c.drawLine(-2,-5,4,-6,q); c.drawLine(4,-6,4,1,q);
                c.drawOval(-5,2,-2,5,q); c.drawOval(1,0,4,3,q); break;
            case 4: // Sliders, with gaps behind knobs
                for(int i=0;i<3;i++) { float yy=-4+i*4, knob=i==1?2:-2;
                    c.drawLine(-5,yy,knob-1.7f,yy,q); c.drawLine(knob+1.7f,yy,5,yy,q);
                    c.drawCircle(knob,yy,1.5f,q); } break;
            case 5: // Handset
                path.moveTo(-4,-5); path.lineTo(-1,-3); path.lineTo(-2,-1);
                path.quadTo(-1,1,2,2); path.lineTo(3,0); path.lineTo(6,3);
                path.lineTo(4,5); path.quadTo(-4,5,-6,-3); path.close(); c.drawPath(path,q); break;
            case 7: // Contact
                c.drawCircle(0,-3,2.5f,q); path.moveTo(-5,5); path.quadTo(-5,0,0,0);
                path.quadTo(5,0,5,5); c.drawPath(path,q); break;
            case 8: c.drawRoundRect(-4,-1,4,5,1,1,q);c.drawArc(-3,-6,3,1,180,180,false,q);break;
            case 9: c.drawCircle(0,0,5,q);c.drawLine(0,0,0,-3,q);c.drawLine(0,0,3,2,q);break;
            case 10: c.drawRoundRect(-5,-4,5,3,1,1,q);c.drawLine(0,3,0,5,q);c.drawLine(-3,5,3,5,q);break;
            case 11: c.drawCircle(0,0,5,q);c.drawCircle(-2,-2,.7f,q);c.drawCircle(2,-2,.7f,q);c.drawCircle(0,2,.7f,q);break;
            case 12: c.drawCircle(0,0,5,q);c.drawLine(0,-1,0,3,q);c.drawCircle(0,-3,.4f,q);break;
            case 6: drawSettingsCog(c,q); break;
        }
        c.restoreToCount(save);
    }

    private void drawSettingsCog(Canvas c, Paint p) {
        // Filled eight-tooth silhouette, with an actual transparent centre.
        android.graphics.Path gear = new android.graphics.Path();
        gear.setFillType(android.graphics.Path.FillType.EVEN_ODD);
        for(int tooth=0;tooth<8;tooth++) {
            for(int j=0;j<4;j++) {
                double a=(tooth*45.0 + (j==0?-22.5:j==1?-13.5:j==2?13.5:22.5)-90)*Math.PI/180;
                float r=(j==1||j==2)?6:4.5f;
                float x=(float)(r*Math.cos(a)), y=(float)(r*Math.sin(a));
                if(tooth==0&&j==0)gear.moveTo(x,y); else gear.lineTo(x,y);
            }
        }
        gear.close(); gear.addCircle(0,0,2.15f,android.graphics.Path.Direction.CW);
        p.setStyle(Paint.Style.FILL); c.drawPath(gear,p);
    }

    private void loadMenuLayout(android.content.SharedPreferences prefs) {
        int[] defaults={2,3,4,5,7,6};
        try {
            String[] parts=prefs.getString("menu_order","2,3,4,5,7,6").split(",");
            int[] order=new int[6]; int seen=0;
            if(parts.length!=6) throw new IllegalArgumentException();
            for(int i=0;i<6;i++) { int id=Integer.parseInt(parts[i]);
                if(id<2 || id>7 || (seen & (1<<id))!=0) throw new IllegalArgumentException();
                seen|=1<<id; order[i]=id;
            }
            menuOrder=order; menuHidden=prefs.getInt("menu_hidden",0)&~(1<<6);
        } catch(Throwable t) { menuOrder=defaults; menuHidden=0; }
    }
    private int[] visibleMenu() {
        loadCoverPreferences(); int[] result=new int[6]; int n=0;
        for(int id:menuOrder) if(id==6 || (menuHidden&(1<<id))==0) result[n++]=id;
        return java.util.Arrays.copyOf(result,n);
    }
    private void menuEditorKey(boolean held) {
        settingsNotice="";
        if(menuEditAction<0) { if(held) menuEditAction=0; else menuEditSelection=(menuEditSelection+1)%6; return; }
        if(!held) { menuEditAction=(menuEditAction+1)%3; return; }
        int[] next=menuOrder.clone(); int hidden=menuHidden; int id=next[menuEditSelection]; int target=menuEditSelection;
        if(menuEditAction==0) target=Math.max(0,target-1);
        else if(menuEditAction==1) target=Math.min(5,target+1);
        else if(id!=6) hidden^=1<<id;
        else { settingsNotice="Settings required"; return; }
        next[menuEditSelection]=next[target]; next[target]=id;
        StringBuilder value=new StringBuilder(); for(int item:next) { if(value.length()>0)value.append(','); value.append(item); }
        try { if(coverPreferences().edit().putString("menu_order",value.toString()).putInt("menu_hidden",hidden).commit()) {
            menuOrder=next; menuHidden=hidden; menuEditSelection=target; selection=0; settingsNotice="Saved";
        } else settingsNotice="Save failed"; } catch(Throwable t) { settingsNotice="Save failed"; }
        menuEditAction=-1;
    }
    private void drawMenuEditor(Canvas c,Paint p) {
        if(menuEditAction>=0) {
            c.drawText(menuItems[menuOrder[menuEditSelection]-2],6,32,p);
            String[] actions={"Move up","Move down",menuOrder[menuEditSelection]==6?"Always visible":(menuHidden&(1<<menuOrder[menuEditSelection]))==0?"Hide":"Show"};
            if(gridMenu){c.drawColor(themeBg());horizon.text(c,p,"Edit menu",6,14,13,themeInk(),true,Paint.Align.LEFT,120);unifiedGrid(c,actions,null,null,menuEditAction);return;}
            for(int i=0;i<3;i++) { int y=39+i*19; horizonRow(c,p,4,y,124,y+17,i==menuEditAction,4); p.setColor(themeInk());c.drawText(actions[i],8,y+12,p); }
        } else {
            if(gridMenu){String[] labels=new String[6],values=new String[6];for(int i=0;i<6;i++){int id=menuOrder[i];labels[i]=menuItems[id-2];values[i]=id==6?"Fixed":(menuHidden&(1<<id))!=0?"Hidden":"Shown";}unifiedGrid(c,labels,values,menuOrder,menuEditSelection);return;}
            for(int i=0;i<6;i++){ int id=menuOrder[i],y=18+i*15; horizonRow(c,p,4,y,124,y+14,i==menuEditSelection,4);p.setColor(i==menuEditSelection?accentColor():themeMuted());drawMenuGlyph(c,p,id,13,y+7); p.setColor(themeInk());p.setTextSize(10);c.drawText(menuItems[id-2],23,y+10,p);p.setTextAlign(Paint.Align.RIGHT);p.setColor(themeMuted());c.drawText(id==6?"Fixed":(menuHidden&(1<<id))!=0?"Hidden":"Shown",121,y+10,p);p.setTextAlign(Paint.Align.LEFT); }
        }
        if(!settingsNotice.isEmpty()){p.setColor(themeMuted());p.setTextSize(9);c.drawText(settingsNotice,6,116,p);}
    }
    private void loadContacts() {
        final int generation=++callLoadGeneration;
        callSelection=0; callDetail=false; clearCallbackConfirmation(); callbackNotice="";
        recentCalls=java.util.Collections.emptyList(); callStatus="Loading...";
        if(!callIdentityAllowed()){callStatus="Contacts hidden";return;}
        final Context ctx; try{ctx=quickContext();}catch(Throwable t){callStatus="Unavailable";return;}
        new Thread(()->{
            java.util.ArrayList<RecentCall> rows=new java.util.ArrayList<>(); String status="";
            try(android.database.Cursor cur=ctx.getContentResolver().query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{"display_name","data1","starred"},null,null,"starred DESC, display_name COLLATE LOCALIZED ASC")) {
                if(cur==null)throw new IllegalStateException();
                java.util.HashSet<String> seen=new java.util.HashSet<>();
                while(cur.moveToNext()) { String name=cur.getString(0),number=cur.getString(1); if(number!=null && seen.add(String.valueOf(name)+"\n"+number)) rows.add(new RecentCall(name,number,0,0,0,cur.getInt(2)!=0)); }
                Log.i(TAG,"CONTACTS loaded="+rows.size());
            }catch(Throwable t){rows.clear();status="Contacts unavailable";Log.w(TAG,"CONTACTS query failed: "+t.getClass().getSimpleName());}
            final String result=status;
            liveHandler.post(()->{if(generation!=callLoadGeneration || menuPage!=7 || !navigationAllowed() || !callIdentityAllowed())return;recentCalls=rows;callStatus=result;if(canTick())submitNavigation();});
        },"X320Contacts").start();
    }
    // Small filled vector star; independent paint avoids changing row text state.
    private void drawFavoriteStar(Canvas c,float x,float y,float radius) {
        Paint starPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        starPaint.setColor(accentColor());
        android.graphics.Path star=new android.graphics.Path();
        for(int i=0;i<10;i++) {
            double angle=-Math.PI/2+i*Math.PI/5;
            float r=i%2==0?radius:radius*.44f;
            float px=x+(float)Math.cos(angle)*r,py=y+(float)Math.sin(angle)*r;
            if(i==0)star.moveTo(px,py);else star.lineTo(px,py);
        }
        star.close();c.drawPath(star,starPaint);
    }
    private void drawContacts(Canvas c,Paint p) {
        if(!callIdentityAllowed()){clearCallbackConfirmation();c.drawText("Contacts hidden",6,43,p);return;}
        if(!callStatus.isEmpty() || recentCalls.isEmpty()){c.drawText(callStatus.isEmpty()?"No contacts":fitAlertText(callStatus,p,116),6,43,p);return;}
        callSelection=Math.min(callSelection,recentCalls.size()-1); RecentCall r=selectedRecentCall();
        if(horizonUI && callDetail){horizon.contactDetail(c,r,true);return;}
        if(callDetail){ boolean confirming=callbackConfirmActive(); if(!confirming)clearCallbackConfirmation();
            p.setColor(themeInk());p.setTypeface(Typeface.DEFAULT_BOLD);p.setTextSize(12);if(confirming)c.drawText("Call this contact?",6,34,p);c.drawText(fitAlertText(callName(r,true),p,116),6,confirming?55:34,p);
            p.setTypeface(Typeface.DEFAULT);p.setTextSize(11);c.drawText(fitAlertText(r.number,p,116),6,confirming?75:54,p);p.setColor(themeMuted());c.drawText(confirming?"Confirm call":fitAlertText(callbackNotice,p,116),6,101,p);return;
        }
        if(gridMenu){unifiedDataGrid(c,null,true,true);return;}
        pageIndicator(c,callSelection,recentCalls.size(),3);
        if(horizonUI){horizon.contacts(c);return;}
        int first=(callSelection/3)*3;
        for(int i=first;i<Math.min(first+3,recentCalls.size());i++){RecentCall item=recentCalls.get(i);int y=20+(i-first)*29;horizonRow(c,p,4,y,124,y+27,i==callSelection,5);
            String name=callName(item,true);p.setColor(themeBg());c.drawCircle(17,y+13.5f,9,p);
            p.setColor(i==callSelection?accentColor():themeInk());p.setTextSize(10);p.setTypeface(Typeface.DEFAULT_BOLD);p.setTextAlign(Paint.Align.CENTER);c.drawText(name.isEmpty()?"?":name.substring(0,name.offsetByCodePoints(0,1)).toUpperCase(Locale.ROOT),17,y+17,p);p.setTextAlign(Paint.Align.LEFT);
            p.setColor(themeInk());p.setTextSize(11);c.drawText(fitAlertText(name,p,item.favorite?79:91),29,y+11,p);if(item.favorite)drawFavoriteStar(c,116,y+8,4.5f);p.setTypeface(Typeface.DEFAULT);p.setTextSize(9);p.setColor(themeMuted());c.drawText(fitAlertText(item.number,p,91),29,y+22,p);}
        p.setColor(themeMuted());p.setTextSize(9);p.setTextAlign(Paint.Align.RIGHT);c.drawText((callSelection+1)+" / "+recentCalls.size(),123,116,p);p.setTextAlign(Paint.Align.LEFT);
    }

    // Recent calls: bounded snapshot and explicit callback confirmation; never log contact data.
    private static final class RecentCall {
        final String name, number;
        final int type;
        final long date, duration;
        final boolean favorite;
        RecentCall(String name, String number, int type, long date, long duration) {
            this(name,number,type,date,duration,false);
        }
        RecentCall(String name, String number, int type, long date, long duration, boolean favorite) {
            this.favorite=favorite;
            this.name = name; this.number = number; this.type = type;
            this.date = date; this.duration = duration;
        }
    }
    private java.util.List<RecentCall> recentCalls = java.util.Collections.emptyList();
    private int callSelection, callLoadGeneration;
    private boolean callDetail;
    private String callStatus = "Loading...";
    private volatile RecentCall callbackPending;
    private volatile long callbackConfirmUntil;
    private String callbackNotice = "";

    private RecentCall selectedRecentCall() {
        return callSelection >= 0 && callSelection < recentCalls.size()
            ? recentCalls.get(callSelection) : null;
    }

    // Restrict callbacks to ordinary presented telephone numbers, not blocked,
    // voicemail, SIP, service codes, or numbers containing post-dial commands.
    private String callbackNumber(RecentCall r) {
        if (r == null || r.number == null || !(r.type == 1 || r.type == 2 || r.type == 3 || r.type == 5 || (r.type == 0 && menuPage==7))) return null;
        String raw = r.number.trim();
        if (!raw.matches("[+0-9(). -]+")) return null;
        String number = raw.replaceAll("[(). -]", "");
        return number.matches("\\+?[0-9]{7,15}") ? number : null;
    }

    private void clearCallbackConfirmation() {
        callbackPending = null;
        callbackConfirmUntil = 0L;
    }

    private boolean callbackConfirmActive() {
        return (menuPage == 5 || menuPage == 7) && callDetail && callbackPending != null
            && callbackPending == selectedRecentCall()
            && SystemClock.elapsedRealtime() < callbackConfirmUntil
            // Native idle rendering temporarily discards liveFrame before drawing.
            // Confirmation must not depend on the frame cache; dialing still does.
            && callIdentityAllowed();
    }

    private String callbackSoftkeyLabel() {
        if (callbackConfirmActive()) return "Hold to Call";
        if ("Call requested".equals(callbackNotice)) return "Done";
        return callIdentityAllowed() && callbackNumber(selectedRecentCall()) != null ? "Hold to Call" : "Done";
    }

    private void handleCallDetailKey(int key, boolean held) {
        boolean confirming = callbackConfirmActive();
        Log.i(TAG, "CALLBACK detail key=" + key + " held=" + held + " confirming=" + confirming);
        if (key == 323) {
            clearCallbackConfirmation(); callbackNotice = "";
            if (!confirming) callDetail = false;
            return;
        }
        if (key != 324) return;
        if ("Call requested".equals(callbackNotice)) {
            clearCallbackConfirmation(); callbackNotice = ""; callDetail = false; return;
        }
        if (popupVisibleFor(navRoot)) { Log.i(TAG, "CALLBACK blocked: notification popup"); clearCallbackConfirmation(); return; }
        RecentCall r = selectedRecentCall();
        String number = callbackNumber(r);
        if (!callIdentityAllowed() || number == null) {
            Log.i(TAG, "CALLBACK blocked: identityAllowed=" + callIdentityAllowed() + " validNumber=" + (number != null));
            clearCallbackConfirmation(); callDetail = false; callbackNotice = ""; return;
        }
        if (!held) return;
        if (!confirming) {
            callbackPending = r; callbackConfirmUntil = SystemClock.elapsedRealtime() + 10000L;
            callbackNotice = ""; Log.i(TAG, "CALLBACK confirmation armed"); return;
        }
        clearCallbackConfirmation();
        // Revalidate immediately before placing the call; never retry automatically.
        boolean nav = navigationAllowed(), tick = canTick(), identity = callIdentityAllowed();
        int status = actualCallStatus(navRoot);
        if (!nav || !tick || !identity || status != CALL_IDLE) {
            Log.i(TAG, "CALLBACK blocked: nav=" + nav + " tick=" + tick + " identity=" + identity + " callStatus=" + status);
            callbackNotice = "Call unavailable"; return;
        }
        Log.i(TAG, "CALLBACK validation passed");
        try {
            Context ctx = quickContext();
            android.telecom.TelecomManager telecom = ctx.getSystemService(android.telecom.TelecomManager.class);
            if (telecom == null || ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                callbackNotice = "Call not permitted";
                Log.i(TAG, "CALLBACK unavailable: missing service or permission"); return;
            }
            telecom.placeCall(android.net.Uri.fromParts("tel", number, null), new android.os.Bundle());
            callbackNotice = "Call requested";
            Log.i(TAG, "CALLBACK native Telecom request submitted");
        } catch (Throwable t) {
            callbackNotice = "Call unavailable";
            Log.w(TAG, "CALLBACK request failed: " + t.getClass().getSimpleName());
        }
    }

    private void loadRecentCalls() {
        final int generation = ++callLoadGeneration;
        callSelection = 0; callDetail = false; clearCallbackConfirmation(); callbackNotice = "";
        recentCalls = java.util.Collections.emptyList(); callStatus = "Loading...";
        final Context ctx;
        try { ctx = quickContext(); } catch (Throwable t) { callStatus = "Unavailable"; return; }
        new Thread(() -> {
            java.util.ArrayList<RecentCall> rows = new java.util.ArrayList<>();
            String status = "";
            try (android.database.Cursor cur = ctx.getContentResolver().query(
                    android.provider.CallLog.Calls.CONTENT_URI,
                    new String[]{"name", "number", "type", "date", "duration", "presentation"},
                    null, null, "date DESC")) {
                if (cur == null) throw new IllegalStateException("No cursor");
                while (rows.size() < 30 && cur.moveToNext()) {
                    // Do not retain withheld/private numbers.
                    boolean presented = cur.getInt(5) == 1;
                    rows.add(new RecentCall(presented ? cur.getString(0) : null,
                        presented ? cur.getString(1) : null, cur.getInt(2), cur.getLong(3), cur.getLong(4)));
                }
                Log.i(TAG, "CALLS loaded=" + rows.size());
            } catch (Throwable t) {
                rows.clear(); status = "Call log unavailable";
                Log.w(TAG, "CALLS query failed: " + t.getClass().getSimpleName());
            }
            final String result = status;
            liveHandler.post(() -> {
                if (generation != callLoadGeneration || menuPage != 5 || !navigationAllowed()) return;
                recentCalls = rows; callStatus = result; callSelection = 0;
                if (canTick()) submitNavigation();
            });
        }, "X320CallLog").start();
    }

    private boolean callIdentityAllowed() {
        loadCoverPreferences(); if(hideCallIdentity) return false;
        try {
            if (!navigationAllowed()) return false;
            Context ctx = quickContext();
            KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            if (km == null) return false;
            if (!km.isDeviceLocked()) return true;
            // Exterior unlock permits call identity only when Android allows
            // lock-screen notifications and private notification details.
            return android.provider.Settings.Secure.getInt(ctx.getContentResolver(),
                    "lock_screen_show_notifications", 0) == 1
                && android.provider.Settings.Secure.getInt(ctx.getContentResolver(),
                    "lock_screen_allow_private_notifications", 0) == 1;
        } catch (Throwable t) { return false; }
    }
    private String callType(int type) {
        switch (type) {
            case 1: return "Incoming";
            case 2: return "Outgoing";
            case 3: return "Missed";
            case 5: return "Rejected";
            case 6: return "Blocked";
            default: return "Call";
        }
    }
    private int callColor(int type) {
        switch (type) {
            case 1: return isLight()?0xff087539:0xff21c769;
            case 2: return isLight()?0xff005db6:0xff389bff;
            case 3: case 5: case 6: return isLight()?0xffb51f35:0xffff454f;
            default: return themeMuted();
        }
    }
    private String callName(RecentCall r, boolean identity) {
        if (!identity) return callType(r.type) + " call";
        if (r.name != null && !r.name.trim().isEmpty()) return r.name;
        return r.number == null || r.number.isEmpty() ? "Unknown" : r.number;
    }
    private String callDate(long date, String pattern) {
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new java.util.Date(date));
    }
    private void drawRecentCalls(Canvas c, Paint p) {
        if (!callIdentityAllowed()) {
            try {
                if (android.provider.Settings.Secure.getInt(quickContext().getContentResolver(),
                        "lock_screen_show_notifications", 0) != 1) {
                    c.drawText("Unlock main phone", 6, 43, p); return;
                }
            } catch (Throwable t) { c.drawText("Unlock main phone", 6, 43, p); return; }
        }
        if (!callStatus.isEmpty() || recentCalls.isEmpty()) {
            c.drawText(callStatus.isEmpty() ? "No recent calls" : fitAlertText(callStatus,p,116), 6, 43, p);
            return;
        }
        boolean identity = callIdentityAllowed();
        callSelection = Math.min(callSelection, recentCalls.size()-1);
        RecentCall r = recentCalls.get(callSelection);
        if(!callDetail){if(gridMenu){unifiedDataGrid(c,null,identity,false);return;}pageIndicator(c,callSelection,recentCalls.size(),3);}
        if(horizonUI){horizon.recent(c,identity);return;}
        if (callDetail) {
            if (callbackConfirmActive()) {
                p.setColor(themeInk()); p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(13);
                c.drawText("Call this contact?", 6, 36, p);
                p.setTextSize(12); c.drawText(fitAlertText(callName(r,true),p,116),6,57,p);
                p.setTypeface(Typeface.DEFAULT); p.setTextSize(11);
                c.drawText(fitAlertText(r.number,p,116),6,76,p);
                p.setColor(accentColor()); c.drawText("Confirm call",6,101,p);
                return;
            }
            clearCallbackConfirmation();
            p.setColor(callColor(r.type)); p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(12);
            c.drawText(callType(r.type), 6, 34, p);
            p.setColor(themeInk()); c.drawText(fitAlertText(callName(r,identity),p,116), 6, 51, p);
            p.setTypeface(Typeface.DEFAULT); p.setTextSize(10);
            if (identity && r.number != null) c.drawText(fitAlertText(r.number,p,116), 6, 66, p);
            c.drawText(callDate(r.date,"MMM d, HH:mm"), 6, 82, p);
            c.drawText("Duration: " + (r.duration/60) + ":" + String.format(Locale.ROOT,"%02d",r.duration%60), 6, 98, p);
            if (!identity) { p.setColor(themeMuted()); c.drawText("Identity hidden", 6, 113, p); }
            else if (!callbackNotice.isEmpty()) { p.setColor(themeMuted()); c.drawText(fitAlertText(callbackNotice,p,116),6,113,p); }
            return;
        }
        int first = (callSelection / 3) * 3;
        for (int j=0; j<3 && first+j<recentCalls.size(); j++) {
            int i=first+j, y=20+j*29;
            RecentCall item=recentCalls.get(i);
            int color=callColor(item.type);
            horizonRow(c,p,4,y,124,y+27,i==callSelection,3);
            if (!horizonUI && i==callSelection) { p.setColor(themeMuted()); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1); c.drawRoundRect(4,y,124,y+27,3,3,p); p.setStyle(Paint.Style.FILL); }
            p.setColor(color); p.setStrokeWidth(1.6f); p.setStrokeCap(Paint.Cap.ROUND);
            if (item.type==2) {
                c.drawLine(11,y+19,21,y+9,p); c.drawLine(15,y+9,21,y+9,p); c.drawLine(21,y+9,21,y+15,p);
            } else {
                c.drawLine(21,y+9,11,y+19,p); c.drawLine(11,y+13,11,y+19,p); c.drawLine(11,y+19,17,y+19,p);
            }
            p.setColor(themeInk()); p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(11);
            c.drawText(fitAlertText(callName(item,identity),p,91),29,y+11,p);
            p.setColor(color); p.setTypeface(Typeface.DEFAULT); p.setTextSize(9);
            c.drawText(fitAlertText(callDate(item.date,"HH:mm") + " · " + callType(item.type),p,91),29,y+22,p);
        }
        p.setColor(themeMuted()); p.setTextSize(9); p.setTextAlign(Paint.Align.RIGHT);
        c.drawText((callSelection+1)+" / "+recentCalls.size(),123,116,p); p.setTextAlign(Paint.Align.LEFT);
    }

    // Quick settings: read real service state; never fake a successful toggle.
    private final String[] quickNames = {"Wi-Fi", "Bluetooth", "Flashlight", "Ringer", "Airplane", "Do not disturb"};
    private int quickSelection;
    private String quickNotice = "";
    private long quickNoticeUntil;

    private Context quickContext() throws Exception {
        return (Context) hudField(navRoot, "mContext");
    }

    // Sonim's stock exterior IdleRskAction holds the actual controller instance.
    private Object flashlightController(Context ctx) throws Exception {
        Object content = hudField(navRoot, "mContentView");
        Object action = hudField(content, "mIdleRskAction");
        Object ctl = hudField(action, "mFlashlightController");
        if (ctl == null) throw new IllegalStateException("Sonim flashlight controller unavailable");
        return ctl;
    }

    private String quickState(int i) {
        try {
            Context ctx = quickContext();
            switch (i) {
                case 0: return ctx.getSystemService(android.net.wifi.WifiManager.class).isWifiEnabled() ? "ON" : "OFF";
                case 1: return ctx.getSystemService(android.bluetooth.BluetoothManager.class).getAdapter().isEnabled() ? "ON" : "OFF";
                case 2: {
                    Object ctl = flashlightController(ctx);
                    // This firmware exposes availability as fields, not isAvailable().
                    if (!hudFlag(ctl, "mHasFlashlight")) return "N/A";
                    boolean enabled = Boolean.TRUE.equals(ctl.getClass().getMethod("isEnabled").invoke(ctl));
                    if (!enabled && !hudFlag(ctl, "mTorchAvailable")) return "N/A";
                    once("qs:torch:ready", "QS Sonim flashlight controller ready");
                    return enabled ? "ON" : "OFF";
                }
                case 3: {
                    int mode = ctx.getSystemService(android.media.AudioManager.class).getRingerMode();
                    return mode == 2 ? "Ring" : mode == 1 ? "Vibrate" : "Silent";
                }
                case 4: return android.provider.Settings.Global.getInt(ctx.getContentResolver(), android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) != 0 ? "ON" : "OFF";
                case 5: {
                    int filter = ctx.getSystemService(android.app.NotificationManager.class).getCurrentInterruptionFilter();
                    return filter == 0 ? "N/A" : filter == 1 ? "OFF" : "ON";
                }
            }
        } catch (Throwable t) { once("qs:read:" + i, "QS state unavailable " + i + ": " + t.getClass().getSimpleName()); }
        return "N/A";
    }

    private void performQuickAction() {
        if (menuPage != 4 || !navigationAllowed()) return;
        int i = quickSelection;
        try {
            Context ctx = quickContext();
            loadCoverPreferences();
            if(restrictQuickSettings) {
                KeyguardManager km=ctx.getSystemService(KeyguardManager.class);
                if(km==null || km.isDeviceLocked()) { quickNotice="Unlock main phone"; quickNoticeUntil=SystemClock.uptimeMillis()+2500L; return; }
            }
            String state = quickState(i);
            if ("N/A".equals(state)) throw new IllegalStateException("state unavailable");
            boolean enable = !"ON".equals(state);
            // Exterior navigation is already gated by the native exterior button lock.
            // Keep Android service permission checks intact; do not dismiss the main keyguard.
            if (!navigationAllowed()) return;
            switch (i) {
                case 0:
                    if (!ctx.getSystemService(android.net.wifi.WifiManager.class).setWifiEnabled(enable)) throw new IllegalStateException("Wi-Fi rejected");
                    break;
                case 1: {
                    android.bluetooth.BluetoothAdapter bt = ctx.getSystemService(android.bluetooth.BluetoothManager.class).getAdapter();
                    if (!(enable ? bt.enable() : bt.disable())) throw new IllegalStateException("Bluetooth rejected");
                    break;
                }
                case 2: {
                    Object ctl = flashlightController(ctx);
                    ctl.getClass().getMethod("setFlashlight", boolean.class).invoke(ctl, enable);
                    break;
                }
                case 3: {
                    android.media.AudioManager am = ctx.getSystemService(android.media.AudioManager.class);
                    int old = am.getRingerMode();
                    am.setRingerMode(old == 2 ? 1 : old == 1 ? 0 : 2);
                    break;
                }
                case 4: {
                    android.net.ConnectivityManager cm = ctx.getSystemService(android.net.ConnectivityManager.class);
                    android.net.ConnectivityManager.class.getMethod("setAirplaneMode", boolean.class).invoke(cm, enable);
                    break;
                }
                case 5:
                    ctx.getSystemService(android.app.NotificationManager.class).setInterruptionFilter(enable ? 2 : 1);
                    break;
            }
            quickNotice = "Requested";
            Log.i(TAG, "QS command " + quickNames[i] + " from " + state);
        } catch (Throwable t) {
            quickNotice = "Unavailable";
            Log.w(TAG, "QS command failed " + quickNames[i], t);
        }
        quickNoticeUntil = SystemClock.uptimeMillis() + 2500L;
    }

    private void drawQuickSettings(Canvas c, Paint p) {
        String[] labels=quickNames;String[] vals=new String[quickNames.length];int[] ids=new int[quickNames.length];for(int i=0;i<vals.length;i++){vals[i]=quickState(i);ids[i]=20+i;}
        if(gridMenu)unifiedGrid(c,labels,vals,ids,quickSelection);
        else{for(int i=0;i<labels.length;i++){float y=18+i*16;boolean sel=i==quickSelection;horizonRow(c,p,4,y,124,y+14,sel,4);p.setColor(sel?accentColor():themeMuted());unifiedGlyph(c,p,ids[i],13,y+7,1);horizon.text(c,p,labels[i],24,y+10,10,sel?accentColor():themeInk(),false,Paint.Align.LEFT,62);horizon.text(c,p,vals[i],121,y+10,9,themeMuted(),false,Paint.Align.RIGHT,35);}}
        if(SystemClock.uptimeMillis()<quickNoticeUntil)horizon.text(c,p,quickNotice,5,116,8,themeMuted(),false,Paint.Align.LEFT,118);

    }

    private void drawHorizonControlGlyph(Canvas c,Paint p,int i,float x,float y){
        int save=c.save();c.translate(x,y);Paint q=new Paint(p);q.setStyle(Paint.Style.STROKE);q.setStrokeWidth(1.2f);q.setStrokeCap(Paint.Cap.ROUND);q.setStrokeJoin(Paint.Join.ROUND);
        android.graphics.Path a=new android.graphics.Path();
        switch(i){
            case 0:c.drawArc(-6,-5,6,7,225,90,false,q);c.drawArc(-3,-2,3,4,225,90,false,q);c.drawCircle(0,3, .7f,q);break;
            case 1:a.moveTo(0,-6);a.lineTo(0,6);a.lineTo(4,3);a.lineTo(-4,-3);a.moveTo(0,-6);a.lineTo(4,-3);a.lineTo(-4,3);c.drawPath(a,q);break;
            case 2:a.moveTo(-4,-5);a.lineTo(4,-5);a.lineTo(4,-2);a.lineTo(2,1);a.lineTo(2,5);a.lineTo(-2,5);a.lineTo(-2,1);a.lineTo(-4,-2);a.close();c.drawPath(a,q);break;
            case 3:a.moveTo(-5,-2);a.lineTo(-2,-2);a.lineTo(1,-5);a.lineTo(1,5);a.lineTo(-2,2);a.lineTo(-5,2);a.close();c.drawPath(a,q);c.drawArc(0,-4,7,4,-65,130,false,q);break;
            case 4:c.drawLine(0,-6,0,6,q);c.drawLine(-5,1,0,-2,q);c.drawLine(0,-2,5,1,q);c.drawLine(-3,5,0,3,q);c.drawLine(0,3,3,5,q);break;
            default:c.drawCircle(0,0,5,q);c.drawLine(-3,0,3,0,q);break;
        }c.restoreToCount(save);
    }

    // Music page: read the current Android media session only while visible.
    private int musicSelection = 1;
    private long musicPollAt = -10000L;
    private MediaController musicController;
    private String musicError = "";

    private MediaController findMusicSession(boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && now - musicPollAt < 900L) return musicController;
        musicPollAt = now;
        musicController = null;
        musicError = "";
        try {
            Context ctx = (Context) hudField(navRoot, "mContext");
            MediaSessionManager manager = ctx.getSystemService(MediaSessionManager.class);
            if (manager == null) { musicError = "Media unavailable"; return null; }
            java.util.List<MediaController> sessions = manager.getActiveSessions(null);
            boolean chosenPlaying = false;
            for (MediaController candidate : sessions) {
                PlaybackState state = candidate.getPlaybackState();
                if (state == null || candidate.getMetadata() == null) continue;
                if ("com.spotify.music".equals(candidate.getPackageName())) {
                    musicController = candidate; break;
                }
                boolean candidatePlaying = state.getState() == PlaybackState.STATE_PLAYING;
                if (musicController == null || (candidatePlaying && !chosenPlaying)) {
                    musicController = candidate;
                    chosenPlaying = candidatePlaying;
                }
            }
            if (musicController != null) once("music:session", "MUSIC session available");
        } catch (Throwable t) {
            musicError = "Media access failed";
            once("music:error", "MUSIC session query failed: " + t.getClass().getSimpleName());
        }
        return musicController;
    }

    private boolean musicActionSupported(PlaybackState state, int action) {
        if (state == null) return false;
        long flags = state.getActions();
        if (action == 0) return (flags & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0;
        if (action == 2) return (flags & PlaybackState.ACTION_SKIP_TO_NEXT) != 0;
        boolean playing = state.getState() == PlaybackState.STATE_PLAYING;
        return (flags & (PlaybackState.ACTION_PLAY_PAUSE |
                (playing ? PlaybackState.ACTION_PAUSE : PlaybackState.ACTION_PLAY))) != 0;
    }

    private void performMusicAction() {
        if (menuPage != 3 || !navigationAllowed()) return;
        try {
            MediaController ctl = findMusicSession(true);
            if (ctl == null) return;
            PlaybackState state = ctl.getPlaybackState();
            if (!musicActionSupported(state, musicSelection)) return;
            MediaController.TransportControls controls = ctl.getTransportControls();
            if (musicSelection == 0) controls.skipToPrevious();
            else if (musicSelection == 2) controls.skipToNext();
            else {
                boolean playing = state.getState() == PlaybackState.STATE_PLAYING;
                long direct = playing ? PlaybackState.ACTION_PAUSE : PlaybackState.ACTION_PLAY;
                if ((state.getActions() & direct) != 0) {
                    if (playing) controls.pause(); else controls.play();
                } else {
                    long t = SystemClock.uptimeMillis();
                    ctl.dispatchMediaButtonEvent(new android.view.KeyEvent(t, t, 0, 85, 0));
                    ctl.dispatchMediaButtonEvent(new android.view.KeyEvent(t, t, 1, 85, 0));
                }
            }
            Log.i(TAG, "MUSIC command=" + musicSelection);
        } catch (Throwable t) { Log.w(TAG, "MUSIC command failed", t); }
    }

    private static final String[] MUSIC_ART_KEYS = {MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON};
    private Bitmap musicArtwork(MediaMetadata meta) {
        if (meta == null) return null;
        for (String key : MUSIC_ART_KEYS) {
            try {
                Bitmap art = meta.getBitmap(key);
                if (art != null && !art.isRecycled()) return art;
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private void drawMusic(Canvas c, Paint p) {
        try {
            MediaController ctl = findMusicSession(false);
            c.drawColor(themeBg());
            if (ctl == null) {
                p.setColor(themeInk()); p.setTextSize(11);
                c.drawText(musicError.isEmpty() ? "No active music" : musicError, 6, 43, p);
                return;
            }
            int accent = accentColors[accentIndex];
            MediaMetadata meta = ctl.getMetadata();
            PlaybackState state = ctl.getPlaybackState();
            boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
            String title = meta == null ? null : meta.getString(MediaMetadata.METADATA_KEY_TITLE);
            String artist = meta == null ? null : meta.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if(horizonUI){horizon.music(c,meta,state,playing,title,artist);return;}
            // Immersive art occupies the full content area; HUD and softkeys remain separate.
            c.drawColor(Color.BLACK);
            Bitmap art = musicArtwork(meta);
            if (art != null) {
                int w=art.getWidth(), h=art.getHeight();
                int sw=Math.min(w,Math.max(1,Math.round(h*128f/120f)));
                int sh=Math.min(h,Math.max(1,Math.round(w*120f/128f)));
                int x=(w-sw)/2, y=(h-sh)/2;
                c.drawBitmap(art,new android.graphics.Rect(x,y,x+sw,y+sh),new android.graphics.RectF(0,0,128,120),new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG));
            } else {
                p.setColor(accentShade()); c.drawRect(0,0,128,120,p);
                p.setColor(accent); p.setTextSize(32); p.setTextAlign(Paint.Align.CENTER);
                c.drawText("\u266b",64,48,p); p.setTextAlign(Paint.Align.LEFT);
            }
            p.setShader(new android.graphics.LinearGradient(0,34,0,100,new int[]{0x00000000,0xd9000000,0xff000000},new float[]{0f,.66f,1f},android.graphics.Shader.TileMode.CLAMP));
            p.setColor(Color.WHITE); c.drawRect(0,34,128,120,p); p.setShader(null);
            p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextSize(14); p.setColor(Color.WHITE);
            c.drawText(fitAlertText(title==null?"Unknown track":title.replace('\n',' '),p,116),6,71,p);
            p.setTypeface(Typeface.DEFAULT); p.setTextSize(10); p.setColor(0xffdddddd);
            c.drawText(fitAlertText(artist==null?"Unknown artist":artist.replace('\n',' '),p,116),6,83,p);
            long duration=meta==null?0:meta.getLong(MediaMetadata.METADATA_KEY_DURATION);
            double pos=state==null?-1:state.getPosition();
            if(pos>=0 && playing && state.getLastPositionUpdateTime()>0)
                pos+=Math.max(0,SystemClock.elapsedRealtime()-state.getLastPositionUpdateTime())*state.getPlaybackSpeed();
            if(duration>0 && pos>=0) pos=Math.min(duration,pos);
            p.setColor(0xff444444); if(horizonUI)c.drawRect(6,91,122,93,p);else c.drawRoundRect(6,90,122,93,1.5f,1.5f,p);
            if(duration>0 && pos>=0) {p.setColor(accent);float ratio=(float)Math.max(0,Math.min(1,pos/duration));if(ratio>0){if(horizonUI)c.drawRect(6,91,6+116*ratio,93,p);else c.drawRoundRect(6,90,6+116*ratio,93,1.5f,1.5f,p);}}
            p.setTextSize(8);p.setColor(0xffcccccc);c.drawText(musicTime((long)pos),6,102,p);
            p.setTextAlign(Paint.Align.RIGHT);c.drawText(musicTime(duration>0?duration:-1),122,102,p);
            p.setTextAlign(Paint.Align.CENTER);
            for(int i=0;i<3;i++) {
                int x=32+i*32; boolean selected=i==musicSelection;
                p.setColor(selected?accent:0xff222222);
                if(horizonUI){if(selected)c.drawRect(x-12,117,x+12,119,p);}else c.drawRoundRect(x-12,104,x+12,119,4,4,p);
                p.setColor(selected?(horizonUI?accent:contrastInk(accent)):Color.WHITE);
                if(!musicActionSupported(state,i)) c.drawText("--",x,115,p);
                else {int saved=c.save();c.translate(x,111.5f);c.scale(.65f,.65f);drawTransportGlyph(c,p,i,playing,0,0);c.restoreToCount(saved);}
            }
            p.setTextAlign(Paint.Align.LEFT);
        } catch(Throwable t) {
            p.setShader(null);p.setTextAlign(Paint.Align.LEFT);p.setColor(themeInk());c.drawColor(themeBg());
            c.drawText("Music unavailable",6,45,p);once("music:draw","MUSIC draw failed: "+t.getClass().getSimpleName());
        }
    }
    private String musicTime(long ms) {
        if(ms<0)return "--:--";
        long sec=ms/1000;return String.format(Locale.ROOT,"%d:%02d",sec/60,sec%60);
    }

    private void drawTransportGlyph(Canvas c,Paint p,int action,boolean playing,float x,float y) {
        if(action==1 && playing){c.drawRect(x-4,y-6,x-1,y+6,p);c.drawRect(x+1,y-6,x+4,y+6,p);return;}
        boolean previous=action==0; float d=previous?-1:1;
        android.graphics.Path triangle=new android.graphics.Path();
        triangle.moveTo(x-5*d,y-6);triangle.lineTo(x+5*d,y);triangle.lineTo(x-5*d,y+6);triangle.close();c.drawPath(triangle,p);
        if(action!=1){float bar=x+7*d;c.drawRect(bar-1,y-6,bar+1,y+6,p);}
    }

    private void drawMusicLines(Canvas c, Paint p, String value, float x, float y, float width, int lines) {
        String rest = value.replace('\n', ' ').trim();
        for (int i=0; i<lines && !rest.isEmpty(); i++) {
            if (i==lines-1) { c.drawText(fitAlertText(rest,p,width),x,y,p); break; }
            int count=p.breakText(rest,true,width,null);
            if (count<=0) break;
            if (count<rest.length()) {
                int space=rest.lastIndexOf(' ',count-1);
                if(space>0) count=space;
            }
            c.drawText(rest.substring(0,count),x,y,p);
            rest=rest.substring(count).trim(); y+=p.getTextSize()+1;
        }
    }

    // Read Sonim's existing status fields; do not change radio or power state.
    private static final java.util.Map<Class<?>, java.util.Map<String, java.util.Optional<Field>>> HUD_FIELDS = new java.util.HashMap<>();
    private static Field cachedHudField(Class<?> type, String name) throws Exception {
        synchronized (HUD_FIELDS) {
            java.util.Map<String, java.util.Optional<Field>> fields = HUD_FIELDS.get(type);
            if (fields == null) { fields = new java.util.HashMap<>(); HUD_FIELDS.put(type, fields); }
            java.util.Optional<Field> entry = fields.get(name);
            if (entry == null) {
                try { Field f = type.getDeclaredField(name); f.setAccessible(true); entry = java.util.Optional.of(f); }
                catch (NoSuchFieldException missing) { entry = java.util.Optional.empty(); }
                fields.put(name, entry);
            }
            return entry.orElse(null);
        }
    }
    private static Object hudField(Object obj, String name) throws Exception {
        Field f = cachedHudField(obj.getClass(), name);
        if (f == null) throw new NoSuchFieldException(name);
        return f.get(obj);
    }

    private static boolean hudFlag(Object obj, String name) throws Exception {
        return Boolean.TRUE.equals(hudField(obj, name));
    }

    private static int hudInt(Object obj, String name) throws Exception {
        return ((Number) hudField(obj, name)).intValue();
    }

    // Unknown fields degrade individually, never back to the stock HUD.
    private static Object hudRead(Object obj, String name) {
        if (obj == null) return null;
        try { Field f = cachedHudField(obj.getClass(), name); return f == null ? null : f.get(obj); }
        catch (Exception ignored) { return null; }
    }
    private static boolean hudOn(Object obj, String name) {
        return Boolean.TRUE.equals(hudRead(obj, name));
    }
    private static int hudNumber(Object obj, String name) {
        Object value = hudRead(obj, name);
        return value instanceof Number ? ((Number)value).intValue() : -1;
    }
    private void hudBars(Canvas c, Paint p, int level, int x) {
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 4; i++) {
            p.setColor(level >= 0 && level <= 4 && i < level ? hudInk() : themeSurface());
            int h = 3 + 3*i;
            c.drawRect(x+4*i, 16-h, x+4*i+3, 16, p);
        }
        if (level < 0 || level > 4) {
            p.setColor(hudInk()); p.setTextSize(9); p.setTextAlign(Paint.Align.CENTER);
            c.drawText("?", x+7, 12, p);
        }
    }
    private Bitmap horizonHud(Object root) {
        Object status=hudRead(root,"mStatusBarView");
        int battery=hudNumber(status,"mBatteryLevel"), cell=hudNumber(status,"mMobileSignalLevel"), wifi=hudNumber(status,"mWifiSignalLevel");
        boolean known=battery>=0&&battery<=100, charging=hudOn(status,"mCharging");
        Bitmap b=Bitmap.createBitmap(128,20,Bitmap.Config.ARGB_8888); Canvas c=new Canvas(b);c.drawColor(themeBg());
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);p.setTypeface(Typeface.DEFAULT_BOLD);p.setColor(hudInk());p.setTextSize(8);
        float x=4;
        if(hudOn(status,"mIsInAirplaneMode")){c.drawText("AIR",x,12,p);x+=19;}
        else {for(int i=0;i<4;i++){p.setColor(cell>=0&&cell<=4&&i<cell?hudInk():themeSurface());c.drawRoundRect(x+i*3.5f,15-(3+i*3),x+i*3.5f+2.5f,15,.7f,.7f,p);}if(cell<0||cell>4){p.setColor(hudInk());c.drawText("?",x+4,11,p);}x+=17;}
        if(hudOn(status,"mIsWifiConnected")){
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.2f);p.setStrokeCap(Paint.Cap.ROUND);
            for(int i=0;i<3;i++){float r=3+2.4f*i;p.setColor(wifi>=i+1&&wifi<=4?hudInk():themeSurface());c.drawArc(x+7-r,14-r,x+7+r,14+r,225,90,false,p);}
            p.setStyle(Paint.Style.FILL);p.setColor(hudInk());c.drawCircle(x+7,14,1,p);x+=16;
        }
        java.util.ArrayList<String> badges=new java.util.ArrayList<>();
        if(hudOn(status,"mIsBTConnected"))badges.add("BT");
        else if(hudOn(status,"mIsBTEnabled"))badges.add("BT+");
        try { Context ctx=(Context)hudField(root,"mContext"); if(notificationPrivacy!=0 && identityAllowed(ctx,true) && !visibleAlerts().isEmpty())badges.add("BELL"); }catch(Throwable ignored){}
        if(hudOn(status,"mIsSilentMode"))badges.add("SL");
        if(hudOn(status,"mIsVibrateMode"))badges.add("VB");
        if(hudOn(status,"mIsAlarmSet"))badges.add("AL");
        if(hudOn(status,"mIsPTTStatusAvailable"))badges.add("PTT");
        if(hudOn(status,"mIsSim2"))badges.add("S2");
        if(hudOn(status,"mIsUsbConnected"))badges.add("USB");
        if(hudOn(status,"mIsLocationAvailable"))badges.add("GPS");
        if(hudOn(status,"mIsFlashLightEnabled"))badges.add("FL");
        p.setColor(hudInk());p.setTextSize(7);p.setTextAlign(Paint.Align.LEFT);
        float limit=charging?87:97;
        for(int i=0;i<badges.size();i++){
            String label=badges.get(i);boolean symbol=label.equals("BT")||label.equals("BT+")||label.equals("BELL")||label.equals("AL")||label.equals("SL")||label.equals("VB");
            float w=symbol?(label.equals("BT+")?15:13):p.measureText(label)+3;
            if(x+w>limit-(i<badges.size()-1?5:0)){if(x+5<=limit)c.drawText("+",x,12,p);break;}
            if(symbol){
                Paint q=new Paint(p);q.setStyle(Paint.Style.STROKE);q.setStrokeWidth(1.1f);q.setStrokeCap(Paint.Cap.ROUND);q.setStrokeJoin(Paint.Join.ROUND);
                float mid=x+5;
                if(label.startsWith("BT")){c.drawLine(mid,2,mid,15,q);c.drawLine(mid,2,mid+3.5f,5.5f,q);c.drawLine(mid+3.5f,5.5f,mid-3.5f,12,q);c.drawLine(mid,15,mid+3.5f,11.5f,q);c.drawLine(mid+3.5f,11.5f,mid-3.5f,5,q);if(label.equals("BT+"))c.drawText("+",x+9,11,p);}
                else if(label.equals("BELL")||label.equals("SL")){drawMenuGlyph(c,p,2,mid,8);if(label.equals("SL"))c.drawLine(x,3,x+10,14,q);}
                else if(label.equals("AL")){c.drawCircle(mid,9,4.5f,q);c.drawLine(mid,6,mid,9,q);c.drawLine(mid,9,mid+2,10,q);c.drawLine(mid-5,3,mid-2,1.5f,q);c.drawLine(mid+5,3,mid+2,1.5f,q);}
                else {c.drawRoundRect(mid-2.5f,3,mid+2.5f,14,1,1,q);c.drawLine(mid-5,5,mid-5,12,q);c.drawLine(mid+5,5,mid+5,12,q);}
            }else c.drawText(label,x,12,p);x+=w;
        }
        if(charging){p.setColor(accentColor());android.graphics.Path bolt=new android.graphics.Path();bolt.moveTo(93,2);bolt.lineTo(88,9);bolt.lineTo(92,9);bolt.lineTo(90,15);bolt.lineTo(97,6);bolt.lineTo(93,6);bolt.close();c.drawPath(bolt,p);}
        int power=known&&battery<=15?(isLight()?0xffb92c39:0xffff454f):accentColor();
        p.setColor(known&&battery<=15?power:hudInk());p.setTextSize(10.5f);p.setTextAlign(Paint.Align.RIGHT);c.drawText(known?battery+"%":"--%",125,13,p);
        p.setColor(themeSurface());c.drawRect(0,18,128,20,p);if(known){p.setColor(power);c.drawRect(0,18,128*battery/100f,20,p);}return b;
    }
    private boolean drawLockedMusic(Canvas c,Object root) {
        loadCoverPreferences();if(!musicLockScreen||root==null)return false;
        int saved=c.save();
        try {
            if(lockField==null||contentField==null||contentLockField==null)return false;
            Object content=contentField.get(root);
            if(!lockField.getBoolean(root)||content==null||!contentLockField.getBoolean(content))return false;
            Context ctx=(Context)hudField(root,"mContext");
            // Treat media metadata as private if the primary device is locked and Android hides notifications.
            if(!identityAllowed(ctx,true)||notificationPrivacy==0)return false;
            KeyguardManager km=ctx.getSystemService(KeyguardManager.class);
            if(km==null)return false;
            if((km.isDeviceLocked()||km.isKeyguardLocked()) && android.provider.Settings.Secure.getInt(ctx.getContentResolver(),"lock_screen_allow_private_notifications",0)!=1)return false;
            MediaController ctl=findMusicSession(false);if(ctl==null)return false;
            PlaybackState st=ctl.getPlaybackState();MediaMetadata meta=ctl.getMetadata();
            if(st==null||meta==null||st.getState()!=PlaybackState.STATE_PLAYING)return false;
            c.scale(c.getWidth()/128f,c.getHeight()/140f);c.clipRect(0,0,128,120);c.drawColor(Color.BLACK);
            Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);Bitmap art=musicArtwork(meta);
            if(art!=null&&!art.isRecycled()){int w=art.getWidth(),h=art.getHeight();int sw=Math.min(w,Math.max(1,Math.round(h*128f/120f))),sh=Math.min(h,Math.max(1,Math.round(w*120f/128f)));int x=(w-sw)/2,y=(h-sh)/2;c.drawBitmap(art,new android.graphics.Rect(x,y,x+sw,y+sh),new android.graphics.RectF(0,0,128,120),p);}
            p.setShader(new android.graphics.LinearGradient(0,0,0,120,new int[]{0x77000000,0x33000000,0xff000000},new float[]{0,.4f,1},android.graphics.Shader.TileMode.CLAMP));c.drawRect(0,0,128,120,p);p.setShader(null);
            Calendar now=Calendar.getInstance();p.setColor(Color.WHITE);p.setTypeface(Typeface.DEFAULT_BOLD);p.setTextAlign(Paint.Align.CENTER);p.setTextSize(32);
            String lockTime=new SimpleDateFormat(clock24Hour?"HH:mm":"h:mm a",Locale.US).format(now.getTime());while(p.measureText(lockTime)>116&&p.getTextSize()>18)p.setTextSize(p.getTextSize()-1);c.drawText(lockTime,64,37,p);
            if(!hideDate){p.setTypeface(Typeface.DEFAULT);p.setTextSize(9);c.drawText(new SimpleDateFormat("EEE, MMM dd",Locale.US).format(now.getTime()).toUpperCase(Locale.US),64,49,p);}
            p.setTextAlign(Paint.Align.LEFT);p.setTypeface(Typeface.DEFAULT_BOLD);p.setTextSize(14);String title=meta.getString(MediaMetadata.METADATA_KEY_TITLE);c.drawText(fitAlertText(title==null?"Unknown track":title,p,116),6,89,p);
            p.setTypeface(Typeface.DEFAULT);p.setTextSize(10);p.setColor(0xffcccccc);String artist=meta.getString(MediaMetadata.METADATA_KEY_ARTIST);if(artist!=null)c.drawText(fitAlertText(artist,p,116),6,102,p);
            long duration=meta.getLong(MediaMetadata.METADATA_KEY_DURATION);double pos=st.getPosition();if(pos>=0&&st.getLastPositionUpdateTime()>0)pos+=Math.max(0,SystemClock.elapsedRealtime()-st.getLastPositionUpdateTime())*st.getPlaybackSpeed();
            p.setColor(0xff444444);c.drawRect(6,111,122,113,p);if(duration>0&&pos>=0){p.setColor(accentColors[accentIndex]);c.drawRect(6,111,6+116*(float)Math.min(1,pos/duration),113,p);}return true;
        }catch(Throwable t){once("music:lock","MUSIC lock fallback: "+t.getClass().getSimpleName());return false;}finally{c.restoreToCount(saved);}
    }

    private Bitmap customHud(Object root) {
        loadCoverPreferences();
        if(horizonUI)return horizonHud(root);
        Object status = hudRead(root, "mStatusBarView");
        int cell = hudNumber(status, "mMobileSignalLevel");
        int wifi = hudNumber(status, "mWifiSignalLevel");
        int battery = hudNumber(status, "mBatteryLevel");
        boolean batteryKnown = battery >= 0 && battery <= 100;
        boolean connected = hudOn(status, "mIsWifiConnected");
        boolean charging = hudOn(status, "mCharging");
        boolean airplane = hudOn(status, "mIsInAirplaneMode");
        Bitmap result = Bitmap.createBitmap(128, 20, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(result);
        c.drawColor(themeBg());
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        if (airplane) {
            p.setColor(hudInk()); p.setTextSize(8); p.setTextAlign(Paint.Align.LEFT);
            c.drawText("AIR", 2, 13, p);
        } else hudBars(c, p, cell, 3);
        if (connected) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f);
            p.setStrokeCap(Paint.Cap.ROUND);
            for (int i=0; i<3; i++) {
                float r=4+3*i;
                p.setColor(wifi >= i+1 && wifi <= 4 ? hudInk() : themeSurface());
                c.drawArc(30-r, 15-r, 30+r, 15+r, 225, 90, false, p);
            }
            p.setStyle(Paint.Style.FILL); p.setColor(hudInk());
            c.drawCircle(30, 15, 1.2f, p);
            if (wifi < 0 || wifi > 4) {
                p.setTextSize(7); p.setTextAlign(Paint.Align.CENTER); c.drawText("?",30,11,p);
            }
        }
        // Compact two-row status badges, with explicit overflow rather than a stock fallback.
        java.util.ArrayList<String> badges = new java.util.ArrayList<>();
        if (hudOn(status,"mIsPTTStatusAvailable")) badges.add("PTT");
        if (hudOn(status,"mIsSim2")) badges.add("S2");
        if (hudOn(status,"mIsUsbConnected")) badges.add("USB");
        if (hudOn(status,"mIsBTConnected")) badges.add("BT");
        else if (hudOn(status,"mIsBTEnabled")) badges.add("BT+");
        if (hudOn(status,"mIsAlarmSet")) badges.add("AL");
        if (hudOn(status,"mIsSilentMode")) badges.add("SL");
        if (hudOn(status,"mIsVibrateMode")) badges.add("VB");
        if (hudOn(status,"mIsLocationAvailable")) badges.add("GPS");
        if (hudOn(status,"mIsFlashLightEnabled")) badges.add("FL");
        p.setColor(hudInk()); p.setTextSize(7); p.setTextAlign(Paint.Align.LEFT);
        int row=0; float x=42;
        for (int i=0;i<badges.size();i++) {
            String label=badges.get(i); float w=p.measureText(label)+3;
            // Reserve space for overflow marker on the second line.
            float limit=row==0?80: (i<badges.size()-1?70:80);
            if (x+w>limit && row==0) { row=1; x=42; limit=i<badges.size()-1?70:80; }
            if (x+w>limit) { c.drawText("+",73,17,p); break; }
            c.drawText(label,x,row==0?8:17,p); x+=w;
        }
        p.setTextSize(10); p.setTextAlign(Paint.Align.RIGHT);
        c.drawText(batteryKnown?battery+"%":"--%",102,14,p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.2f);
        c.drawRoundRect(105,5,124,15,2,2,p);
        p.setStyle(Paint.Style.FILL); c.drawRect(125,8,127,12,p);
        if (batteryKnown) c.drawRect(107,7,107+15*battery/100f,13,p);
        if (charging) {
            android.graphics.Path bolt=new android.graphics.Path();
            bolt.moveTo(116,2); bolt.lineTo(110,11); bolt.lineTo(115,11);
            bolt.lineTo(113,18); bolt.lineTo(121,8); bolt.lineTo(116,8); bolt.close();
            p.setColor(themeBg()); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2);
            c.drawPath(bolt,p); p.setStyle(Paint.Style.FILL); p.setColor(hudInk()); c.drawPath(bolt,p);
        }
        return result;
    }

    // All normal status-region updates use our own bitmap, across native screen states.
    private void installStatusTheme(ClassLoader loader) {
        try {
            Class<?> root = Class.forName("com.android.systemui.externaldisplay.RootView", false, loader);
            XposedBridge.hookAllMethods(root, "updateDisplay", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length != 2 || !(param.args[0] instanceof Bitmap)
                                || !Integer.valueOf(0).equals(param.args[1])) return;
                        Bitmap b=(Bitmap)param.args[0];
                        if (b.getWidth()!=128 || b.getHeight()!=20) return;
                        param.args[0]=customHud(param.thisObject);
                        synchronized(seen) {
                            if(seen.add("hud:always")) Log.i(TAG,"HUD v0.7.4.1 custom status active");
                        }
                    } catch(Throwable t) {
                        // Exceptional rendering failures must not crash SystemUI.
                        Log.w(TAG,"HUD rendering failed",t);
                    }
                }
            });
        } catch(Throwable t) { Log.w(TAG,"HUD hook failed",t); }
    }

    // Restyle only idle-state softkeys; retain original labels and actions.
    private void installSoftkeyTheme(ClassLoader loader) {
        try {
            Class<?> states = Class.forName(
                "com.android.systemui.externaldisplay.ExternalUIStates", false, loader);
            final Class<?> idle = Class.forName(
                "com.android.systemui.externaldisplay.IdleState", false, loader);
            final String[] names = {"mSoftTextPaint", "mSoftbgPaint", "mDividerPaint"};
            
            final Field[] fields = new Field[names.length];
            for (int i = 0; i < names.length; i++) {
                fields[i] = states.getDeclaredField(names[i]);
                fields[i].setAccessible(true);
            }
            for (String method : new String[]{"drawSoftbar", "drawLeftSoft"}) {
                XposedBridge.hookAllMethods(states, method, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!idle.isInstance(param.thisObject)) return;
                        int[] colors = {softkeyInk(), themeBg(), themeSurface()};
                        Paint[] paints = new Paint[fields.length];
                        int[] original = new int[fields.length];
                        try {
                            for (int i = 0; i < fields.length; i++) {
                                paints[i] = (Paint) fields[i].get(param.thisObject);
                                if (paints[i] != null) original[i] = paints[i].getColor();
                            }
                            param.setObjectExtra("x320.soft.paints", paints);
                            param.setObjectExtra("x320.soft.colors", original);
                            for (int i = 0; i < paints.length; i++) {
                                if (paints[i] != null) paints[i].setColor(
                                    (original[i] & 0xff000000) | (colors[i] & 0x00ffffff));
                            }
                            synchronized (seen) {
                                if (seen.add("theme:soft:" + method))
                                    Log.i(TAG, "THEME idle softkeys: " + method);
                            }
                        } catch (Throwable t) {
                            restoreSoftPaints(param);
                            Log.w(TAG, "Softkey theme failed", t);
                        }
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        restoreSoftPaints(param);
                    }
                });
            }
        } catch (Throwable t) { Log.w(TAG, "Softkey theme hook failed", t); }
    }

    private void restoreSoftPaints(XC_MethodHook.MethodHookParam param) {
        try {
            Paint[] paints = (Paint[]) param.getObjectExtra("x320.soft.paints");
            int[] colors = (int[]) param.getObjectExtra("x320.soft.colors");
            if (paints == null || colors == null) return;
            for (int i = paints.length - 1; i >= 0; i--) {
                if (paints[i] != null) paints[i].setColor(colors[i]);
            }
        } catch (Throwable t) { Log.w(TAG, "Softkey paint restore failed", t); }
    }

    private final Set<String> seen = new HashSet<>();

    private void trace(ClassLoader loader, String name, String method) {
        try {
            Class<?> cls = Class.forName(
                "com.android.systemui.externaldisplay." + name, false, loader);
            XposedBridge.hookAllMethods(cls, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        StringBuilder msg = new StringBuilder(name + "." + method);
                        if (param.thisObject != null)
                            msg.append(" receiver=").append(param.thisObject.getClass().getSimpleName());
                        for (Object arg : param.args) {
                            if (arg instanceof Bitmap) {
                                Bitmap b = (Bitmap) arg;
                                msg.append(" Bitmap=").append(b.getWidth()).append("x").append(b.getHeight())
                                   .append(" config=").append(b.getConfig());
                            } else if (arg instanceof Canvas) {
                                Canvas c = (Canvas) arg;
                                msg.append(" Canvas=").append(c.getWidth()).append("x").append(c.getHeight())
                                   .append(" clip=").append(c.getClipBounds());
                            } else if (arg instanceof Integer) {
                                msg.append(" int=").append(arg);
                            }
                        }
                        synchronized (seen) {
                            if (seen.size() >= 120 || !seen.add(msg.toString())) return;
                        }
                        Log.i(TAG, "TRACE " + msg);
                        String key = "fields:" + name;
                        synchronized (seen) { if (!seen.add(key)) return; }
                        for (Field f : cls.getDeclaredFields()) {
                            String desc = name + "." + f.getName() + " : " + f.getType().getName();
                            try {
                                if (Bitmap.class.isAssignableFrom(f.getType())) {
                                    f.setAccessible(true);
                                    Bitmap b = (Bitmap) f.get(param.thisObject);
                                    if (b != null) desc += " = " + b.getWidth() + "x" + b.getHeight();
                                }
                            } catch (Throwable ignored) { }
                            Log.i(TAG, "FIELD " + desc);
                        }
                    } catch (Throwable t) { Log.w(TAG, "Trace failed", t); }
                }
            });
        } catch (Throwable t) { Log.w(TAG, "Unable to trace " + name + "." + method, t); }
    }

    // Only the fully authorized idle navigation frame receives a widget.
    private void drawHomeClock(Canvas canvas) {
        loadCoverPreferences();
        if(clockWidget==0 || !navigationAllowed() || !alertListAllowed()) {drawClock(canvas);return;}
        int mode=clockWidget;
        String title=null, subtitle=null;
        Bitmap artwork=null;
        boolean playing=false;
        try {
            if(mode==1) {
                MediaController ctl=findMusicSession(false);
                MediaMetadata meta=ctl==null?null:ctl.getMetadata();
                PlaybackState state=ctl==null?null:ctl.getPlaybackState();
                playing=state!=null && state.getState()==PlaybackState.STATE_PLAYING;
                if(meta!=null && state!=null && (playing || state.getState()==PlaybackState.STATE_PAUSED)) {
                    title=meta.getString(MediaMetadata.METADATA_KEY_TITLE);
                    if(title==null || title.trim().isEmpty())title="Unknown track";
                    subtitle=meta.getString(MediaMetadata.METADATA_KEY_ARTIST);
                    artwork=musicArtwork(meta);
                }
                if(title==null && !widgetAutoHide) {title="No active music";subtitle="";}
            } else if(mode==3) {
                weatherRequest(false); WeatherData w=weatherCurrent();
                if(w!=null){title=weatherTemp(w.temp);subtitle=weatherCondition(w.code)+(weatherStale(w)?" · Cached":"");}
                else if(!widgetAutoHide || weatherZip.isEmpty()){title=weatherZip.isEmpty()?"Set weather ZIP":"Weather unavailable";subtitle=weatherZip.isEmpty()?"Clock settings":"Open Weather";}
            } else if(mode==2) {
                java.util.ArrayList<CoverAlert> rows=visibleAlerts();
                int count=rows.size();
                if(count>0) {
                    title=notificationCount ? count+(count==1?" notification":" notifications") : "New alerts";
                    if(notificationPrivacy!=0) {
                        java.util.LinkedHashSet<String> labels=new java.util.LinkedHashSet<>();
                        for(int i=0;i<rows.size() && labels.size()<2;i++) labels.add(alertLabel(rows.get(i)));
                        subtitle=android.text.TextUtils.join(" · ",labels);
                    } else subtitle="";
                } else if(!widgetAutoHide) {title="No new alerts";subtitle="";}
            }
        } catch(Throwable t) {once("widget:data","WIDGET data unavailable: "+t.getClass().getSimpleName());}
        if(title==null) {drawClock(canvas);return;}
        if(horizonUI){horizon.widget(canvas,mode,title,subtitle,artwork,playing);return;}
        int saved=canvas.save();
        try {
            canvas.scale(canvas.getWidth()/128f,canvas.getHeight()/140f);
            canvas.clipRect(0,0,128,120);canvas.drawColor(themeBg());
            int faceSave=canvas.save();
            try {canvas.translate(19.2f,0);canvas.scale(.70f,.70f);renderClockFace(canvas,clockFace);}
            finally {canvas.restoreToCount(faceSave);}
            Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            if(horizonUI){p.setColor(isLight()?0xffdddddd:0xff292929);canvas.drawRect(8,83,120,83.5f,p);p.setColor(accentColor());canvas.drawRect(5,90,7,114,p);}
            else {p.setColor(themeSurface());canvas.drawRoundRect(5,85,123,118,6,6,p);}
            if(mode==1 && artwork!=null && !artwork.isRecycled()) {
                int w=artwork.getWidth(),h=artwork.getHeight(),sz=Math.min(w,h);
                canvas.drawBitmap(artwork,new android.graphics.Rect((w-sz)/2,(h-sz)/2,(w-sz)/2+sz,(h-sz)/2+sz),new android.graphics.RectF(9,89,34,114),p);
            } else {
                if(!horizonUI){p.setColor(accentShade());canvas.drawRoundRect(9,89,34,114,4,4,p);}
                p.setColor(accentColor());if(mode==3)drawWeatherIcon(canvas,p,21.5f,101.5f,weatherCurrent());else drawMenuGlyph(canvas,p,mode==1?3:2,21.5f,101.5f);
            }
            p.setStyle(Paint.Style.FILL);p.setTextAlign(Paint.Align.LEFT);
            p.setTypeface(Typeface.DEFAULT_BOLD);p.setTextSize(horizonUI&&mode==3?14:10);p.setColor(themeInk());
            canvas.drawText(fitAlertText(title.replace('\n',' '),p,mode==1?65:78),39,horizonUI&&mode==3?100:99,p);
            p.setTypeface(Typeface.DEFAULT);p.setTextSize(8);p.setColor(themeMuted());
            if(subtitle!=null)canvas.drawText(fitAlertText(subtitle.replace('\n',' '),p,mode==1?65:78),39,110,p);
            if(mode==1 && playing) {p.setColor(accentColor());canvas.drawRect(109,96,112,107,p);canvas.drawRect(115,96,118,107,p);}
        } catch(Throwable t) {once("widget:render","WIDGET renderer unavailable: "+t.getClass().getSimpleName());}
        finally {canvas.restoreToCount(saved);}
    }

    private volatile String weatherZip="";
    private volatile boolean weatherF=true;
    private boolean weatherEditing, weatherSettings;
    private int weatherSettingsSelection;
    private String weatherDraft="00000";
    private int weatherDigit;
    private volatile WeatherData weatherData;
    private boolean weatherBusy;
    private long weatherAttempt=-3600000L;
    private String weatherAttemptZip="";
    private String weatherCacheCheckedZip;
    private long weatherGeneration;
    private void invalidateWeatherCache() {
        weatherGeneration++;
        weatherData=null;
        weatherCacheCheckedZip=null;
        weatherAttemptZip="";
    }
    private static final class WeatherData {
        String zip,place; double temp,high,low; int code; long fetched;
    }
    private void weatherEditKey(boolean held) {
        if(!held){char[] a=weatherDraft.toCharArray();a[weatherDigit]=(char)('0'+(a[weatherDigit]-'0'+1)%10);weatherDraft=new String(a);return;}
        if(weatherDigit<4){weatherDigit++;return;}
        try {if(coverPreferences().edit().putString("weather_zip",weatherDraft).remove("weather_cache").commit()){
            weatherZip=weatherDraft;invalidateWeatherCache();weatherEditing=false;settingsNotice="Saved";
        }}catch(Exception e){settingsNotice="Save failed";}
    }
    private void drawWeatherEditor(Canvas c,Paint p){
        if(horizonUI){horizon.zip(c);return;}
        p.setColor(themeInk());p.setTextSize(11);c.drawText("US ZIP code",6,37,p);
        for(int i=0;i<5;i++){float x=6+i*24;p.setColor(i==weatherDigit?accentShade():themeSurface());c.drawRoundRect(x,47,x+20,77,4,4,p);p.setColor(i==weatherDigit?accentColor():themeInk());p.setTextSize(20);c.drawText(weatherDraft.substring(i,i+1),x+4,69,p);}
        p.setColor(themeMuted());p.setTextSize(9);c.drawText("Tap digit / hold advance",6,93,p);
        c.drawText("Hold last digit to save",6,105,p);
    }
    private static org.json.JSONObject weatherJson(String url) throws Exception {
        javax.net.ssl.HttpsURLConnection conn=(javax.net.ssl.HttpsURLConnection)new java.net.URL(url).openConnection();
        conn.setConnectTimeout(7000);conn.setReadTimeout(7000);conn.setInstanceFollowRedirects(false);
        try {if(conn.getResponseCode()!=200)throw new java.io.IOException("HTTP "+conn.getResponseCode());
            try(java.io.InputStream in=conn.getInputStream();java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()){
                byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1){if(out.size()+n>131072)throw new java.io.IOException("Response too large");out.write(b,0,n);}return new org.json.JSONObject(out.toString("UTF-8"));}
        }finally{conn.disconnect();}
    }
    private WeatherData weatherCurrent(){WeatherData w=weatherData;return w!=null&&w.zip.equals(weatherZip)&&System.currentTimeMillis()-w.fetched>=0&&System.currentTimeMillis()-w.fetched<86400000L?w:null;}
    private boolean weatherStale(WeatherData w){return System.currentTimeMillis()-w.fetched>=1800000L;}
    private void weatherRequest(boolean force){
        final String zip=weatherZip;
        if(zip.length()!=5)return;
        for(int i=0;i<5;i++)if(zip.charAt(i)<'0'||zip.charAt(i)>'9')return;
        if(weatherBusy)return;
        WeatherData current=weatherCurrent();
        if(!force && current!=null && !weatherStale(current))return;
        final android.content.SharedPreferences prefs;
        if(!zip.equals(weatherCacheCheckedZip)) {
            try{prefs=coverPreferences();}catch(Exception e){return;}
            weatherCacheCheckedZip=zip;
            if(weatherData==null){try{org.json.JSONObject j=new org.json.JSONObject(prefs.getString("weather_cache",""));WeatherData w=new WeatherData();w.zip=j.getString("zip");w.place=j.getString("place");w.temp=j.getDouble("temp");w.high=j.getDouble("high");w.low=j.getDouble("low");w.code=j.getInt("code");w.fetched=j.getLong("fetched");if(zip.equals(w.zip))weatherData=w;}catch(Exception ignored){}}
        } else {
            long now=SystemClock.elapsedRealtime();
            if(zip.equals(weatherAttemptZip)&&now-weatherAttempt<(force?15000L:300000L))return;
            try{prefs=coverPreferences();}catch(Exception e){return;}
        }
        long now=SystemClock.elapsedRealtime();WeatherData cached=weatherCurrent();
        if((!force&&cached!=null&&!weatherStale(cached)) || (zip.equals(weatherAttemptZip)&&now-weatherAttempt<(force?15000L:300000L)))return;
        final long generation=weatherGeneration;
        weatherBusy=true;weatherAttempt=now;weatherAttemptZip=zip;
        new Thread(()->{WeatherData result=null;try{
            org.json.JSONObject geo=weatherJson("https://geocoding-api.open-meteo.com/v1/search?name="+zip+"&countryCode=US&count=1&language=en").getJSONArray("results").getJSONObject(0);
            double lat=geo.getDouble("latitude"),lon=geo.getDouble("longitude");
            org.json.JSONObject forecast=weatherJson("https://api.open-meteo.com/v1/forecast?latitude="+lat+"&longitude="+lon+"&current=temperature_2m,weather_code&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1");
            org.json.JSONObject cur=forecast.getJSONObject("current"),daily=forecast.getJSONObject("daily");
            WeatherData w=new WeatherData();w.zip=zip;w.place=geo.getString("name");w.temp=cur.getDouble("temperature_2m");w.code=cur.getInt("weather_code");w.high=daily.getJSONArray("temperature_2m_max").getDouble(0);w.low=daily.getJSONArray("temperature_2m_min").getDouble(0);w.fetched=System.currentTimeMillis();result=w;
        }catch(Exception e){Log.w(TAG,"WEATHER fetch failed: "+e.getClass().getSimpleName());}
        final WeatherData w=result;liveHandler.post(()->{weatherBusy=false;if(generation!=weatherGeneration)return;if(w!=null&&zip.equals(weatherZip)&&clockWidget==3){weatherData=w;try{org.json.JSONObject j=new org.json.JSONObject();j.put("zip",w.zip).put("place",w.place).put("temp",w.temp).put("high",w.high).put("low",w.low).put("code",w.code).put("fetched",w.fetched);prefs.edit().putString("weather_cache",j.toString()).apply();}catch(Exception ignored){}Log.i(TAG,"WEATHER forecast updated");}if((menuPage==0||menuPage==8)&&navigationAllowed()&&canTick())submitNavigation();});
        },"X320Weather").start();
    }
    private String weatherTemp(double c){return Math.round(weatherF?c*1.8+32:c)+(weatherF?"°F":"°C");}
    private String weatherCondition(int code){if(code==0)return "Clear";if(code<=2)return "Partly cloudy";if(code==3)return "Overcast";if(code==45||code==48)return "Fog";if(code>=95)return "Thunderstorm";if(code>=71&&code<=77||code==85||code==86)return "Snow";if(code>=51&&code<=67||code>=80&&code<=82)return "Rain";return "Unknown";}
    private void drawWeatherIcon(Canvas c,Paint p,float x,float y,WeatherData w){
        int code=w==null?-1:w.code;p.setStyle(Paint.Style.FILL);p.setColor(accentColor());
        if(code>=0&&code<=2){c.drawCircle(x+3,y-3,4,p);p.setStrokeWidth(1);for(int i=0;i<8;i++){double a=i*Math.PI/4;c.drawLine(x+3+(float)Math.cos(a)*5,y-3+(float)Math.sin(a)*5,x+3+(float)Math.cos(a)*7,y-3+(float)Math.sin(a)*7,p);}if(code==0)return;}
        p.setColor(themeInk());c.drawCircle(x-4,y+1,4,p);c.drawCircle(x+1,y-1,5,p);c.drawRoundRect(x-8,y+1,x+8,y+6,3,3,p);
        if(code>=51){p.setColor(accentColor());p.setStrokeWidth(1.4f);for(int i=-1;i<=1;i++)c.drawLine(x+i*5,y+8,x+i*5-1,y+11,p);}
    }
    private void drawWeatherDetails(Canvas c,Paint p){
        weatherRequest(false);WeatherData w=weatherCurrent();p.setColor(themeInk());p.setTextSize(11);
        if(w==null){c.drawText(weatherZip.isEmpty()?"Set ZIP in Clock":"Weather unavailable",6,39,p);if(weatherBusy)c.drawText("Updating...",6,56,p);}
        else if(horizonUI){horizon.weather(c,w);return;
        } else {c.drawText(fitAlertText(w.place,p,116),6,30,p);drawWeatherIcon(c,p,19,48,w);p.setColor(themeInk());p.setTextSize(25);p.setTypeface(Typeface.DEFAULT_BOLD);c.drawText(weatherTemp(w.temp),36,57,p);p.setTypeface(Typeface.DEFAULT);p.setTextSize(11);c.drawText(weatherCondition(w.code),6,73,p);c.drawText("H "+weatherTemp(w.high)+"  L "+weatherTemp(w.low),6,88,p);p.setColor(themeMuted());p.setTextSize(9);c.drawText(weatherStale(w)?"Cached forecast":"Updated forecast",6,101,p);}
        p.setColor(themeMuted());p.setTextSize(8);c.drawText("Open-Meteo / GeoNames",6,115,p);
    }

    private void drawClock(Canvas canvas) {
        int saved = canvas.save();
        try {
            float width = canvas.getWidth();
            float height = canvas.getHeight();
            canvas.scale(width / 128f, height / 140f);
            // Preserve the bottom 20 pixels for the original softkey renderer.
            canvas.clipRect(0f, 0f, 128f, 120f);
            canvas.drawColor(themeBg());
            loadCoverPreferences();
            renderClockFace(canvas,clockFace);
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    // Draw in the 128x120 logical content area, leaving native softkeys untouched.
    private void renderClockFace(Canvas c, int face) {
        if(horizonUI){horizon.clock(c,face);return;}
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Calendar now = Calendar.getInstance();
        int ink = clockAccent ? accentColor() : themeInk();
        int secondInk = secondsAccent ? accentColor() : themeMuted();
        int dateInk = themeInk();
        String time = new SimpleDateFormat(clock24Hour?"HH:mm":"h:mm", Locale.US).format(now.getTime());
        String seconds = new SimpleDateFormat("ss",Locale.US).format(now.getTime());
        String period = clock24Hour?"":new SimpleDateFormat("a",Locale.US).format(now.getTime());
        float cx=64, cy=58;
        if (face==3 || face==4) {
            if(face==4) {
                p.setColor(themeSurface()); c.drawRoundRect(5,25,123,92,5,5,p);
            }
            int digitalInk = face==4 && !clockAccent ? accentColor() : ink;
            p.setTypeface(face==4?Typeface.MONOSPACE:Typeface.DEFAULT_BOLD);
            p.setColor(digitalInk); p.setTextSize(face==4?32:37); p.setTextAlign(Paint.Align.CENTER);
            c.drawText(time,64,64,p);
            p.setTextSize(14); p.setColor(secondInk);
            String sub=(hideSeconds?"":seconds)+(hideSeconds||period.isEmpty()?"":"  ")+period;
            c.drawText(sub,64,83,p);
        } else {
            boolean hybrid=face==5;
            if(hybrid) { cy=38; }
            float scale=hybrid?0.64f:1f;
            int saved=c.save();
            try {
                c.scale(scale,scale,cx,cy);
                if(face!=2) {
                    p.setColor(face==1?accentColor():themeMuted()); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f);
                    c.drawCircle(cx,cy,44,p);
                }
                p.setColor(ink); p.setStyle(Paint.Style.STROKE);
                for(int i=0;i<60;i++) {
                    boolean major=i%5==0;
                    if(face==2 && !major) continue;
                    double angle=Math.toRadians(i*6);
                    float inner=major?(face==2?36:34):39, outer=41;
                    p.setStrokeWidth(major?2:1);
                    c.drawLine(cx+inner*(float)Math.sin(angle),cy-inner*(float)Math.cos(angle),cx+outer*(float)Math.sin(angle),cy-outer*(float)Math.cos(angle),p);
                }
                if(face==1) {
                    p.setStyle(Paint.Style.FILL); p.setColor(ink); p.setTextSize(9); p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextAlign(Paint.Align.CENTER);
                    c.drawText("12",cx,cy-25,p); c.drawText("3",cx+27,cy+3,p); c.drawText("6",cx,cy+31,p); c.drawText("9",cx-27,cy+3,p);
                }
                float hours=now.get(Calendar.HOUR), minutes=now.get(Calendar.MINUTE), sec=now.get(Calendar.SECOND);
                drawHand(c,p,cx,cy,(hours+minutes/60f)*30f,24,face==2?3:4,ink);
                drawHand(c,p,cx,cy,minutes*6f,35,face==2?2:3,ink);
                if(!hideSeconds) drawHand(c,p,cx,cy,sec*6f,38,1.5f,secondInk);
                p.setStyle(Paint.Style.FILL); p.setColor(ink); c.drawCircle(cx,cy,3,p);
            } finally { c.restoreToCount(saved); }
            if(hybrid) {
                p.setTypeface(Typeface.DEFAULT_BOLD); p.setTextAlign(Paint.Align.CENTER); p.setTextSize(25); p.setColor(ink);
                c.drawText(time,64,92,p);
                p.setTextSize(10); p.setColor(secondInk);
                c.drawText((hideSeconds?"":seconds)+(hideSeconds||period.isEmpty()?"":"  ")+period,64,104,p);
            }
        }
        if(!hideDate) {
            p.setStyle(Paint.Style.FILL); p.setTypeface(Typeface.create("sans-serif",Typeface.BOLD)); p.setTextSize(12); p.setTextAlign(Paint.Align.CENTER); p.setColor(dateInk);
            c.drawText(new SimpleDateFormat("EEE dd MMM",Locale.US).format(now.getTime()).toUpperCase(Locale.US),64,116,p);
        }
    }

    private void drawHand(Canvas canvas, Paint paint, float cx, float cy,
                          float degrees, float length, float thickness, int color) {
        double angle = Math.toRadians(degrees);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        paint.setStrokeWidth(thickness);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLine(cx, cy,
            cx + length * (float)Math.sin(angle),
            cy - length * (float)Math.cos(angle), paint);
    }
}
