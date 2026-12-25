package app.phonelink.host;

import android.app.Instrumentation;
import android.os.*;
import android.net.Uri;

/** Zygote-owned process; AMS retains shell delegation until this instrumentation ends. */
public final class HostInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle arguments){start();}
    @Override public void onStart(){
        try{
            // --no-restart keeps the UI process alive when this process exits. Its
            // already-created VM needs local non-SDK access; system permission checks remain.
            if(!org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/app/","Landroid/os/","Landroid/content/","Landroid/telephony/","Landroid/telecom/","Lcom/android/internal/"))
                throw new IllegalStateException("Framework API access unavailable");
            android.app.UiAutomation ui=getUiAutomation(android.app.UiAutomation.FLAG_DONT_USE_ACCESSIBILITY);
            ui.adoptShellPermissionIdentity();
            if(Build.VERSION.SDK_INT<31){
                // On Android 11 (API 30), adopting RECORD_AUDIO from com.android.shell redirects
                // AppOps OP_RECORD_AUDIO (27) checks to uid 2000 (com.android.shell), which is always
                // in cached [cch-s] state and gets hard-denied by AudioPolicyService.
                // After initial adoption (which grants QUERY_ALL_PACKAGES), re-adopt every shell
                // permission except RECORD_AUDIO so AudioRecord checks app.phonelink.host's own
                // foreground RECORD_AUDIO grant while keeping CAPTURE_AUDIO_OUTPUT and telephony perms.
                try{
                    String[] shellPerms=getTargetContext().getPackageManager()
                        .getPackageInfo("com.android.shell",android.content.pm.PackageManager.GET_PERMISSIONS)
                        .requestedPermissions;
                    java.util.ArrayList<String> filtered=new java.util.ArrayList<>();
                    if(shellPerms!=null){
                        for(String p:shellPerms){
                            if(!android.Manifest.permission.RECORD_AUDIO.equals(p))filtered.add(p);
                        }
                    }
                    if(!filtered.isEmpty()){
                        ui.adoptShellPermissionIdentity(filtered.toArray(new String[0]));
                        android.util.Log.i("PhonePrivilege","Adopted "+filtered.size()+" shell permissions (excluded RECORD_AUDIO for Android 11)");
                    }
                }catch(Exception err){
                    android.util.Log.w("PhonePrivilege","Failed to filter shell permissions; keeping full adoption",err);
                }
            }
            ShellPlatform.instrumentation=this;
            ShellPlatform.instrumentedContext=getTargetContext();
            if(getTargetContext().checkSelfPermission("android.permission.CAPTURE_AUDIO_OUTPUT")!=0)
                throw new SecurityException("Shell capture permission unavailable");
            PrivilegedBridge bridge=new PrivilegedBridge(android.os.Process.myUid());
            while(true){
                try{
                    Bundle extras=new Bundle();extras.putBinder("bridge",bridge);extras.putInt("version",BuildConfig.VERSION_CODE);
                    Bundle result=getTargetContext().getContentResolver().call(Uri.parse("content://app.phonelink.host.bridge"),"attach",null,extras);
                    if(result==null||!result.getBoolean("accepted"))throw new IllegalStateException("APK version mismatch");
                }catch(Exception error){bridge.disconnect();android.util.Log.e("PhonePrivilege","Binder handoff failed",error);}
                Thread.sleep(3000);
            }
        }catch(Throwable error){
            android.util.Log.e("PhonePrivilege","Privilege process failed",error);
            Bundle result=new Bundle();result.putString("error",error.toString());finish(1,result);
        }
    }
}
