import android.content.Context;
import android.media.*;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/** 16k/mono PCM16 wire audio. HAL uplink requires duplicating mono to stereo. */
final class CallAudio {
    final Context context;
    final Consumer<byte[]> downlink;
    final Consumer<String> ended;
    final BooleanSupplier answered;
    final ArrayBlockingQueue<byte[]> uplink = new ArrayBlockingQueue<>(10); // max 200 ms
    final AudioCounters counters=new AudioCounters();
    volatile String gate="waiting-route";
    volatile int mode, route=-1, output=-1, outputFlags, sessionId=-1, txReopens;
    volatile boolean profileVerified, useMono, uplinkDisabled;
    boolean openedInCall, preferMono;
    AudioDeviceInfo preferredTx;
    volatile boolean running;
    volatile AudioRecord record;
    volatile AudioTrack track;
    Thread capture, playback;
    CallAudio(Context context, Consumer<byte[]> downlink, Consumer<String> ended, BooleanSupplier answered) {
        this.context=context;this.downlink=downlink;this.ended=ended;this.answered=answered;
    }
    void checkMode() throws IOException {
        if(context.getSystemService(AudioManager.class).getMode()!=AudioManager.MODE_IN_CALL)throw new IOException("Not in cellular call audio mode");
    }
    static AudioDeviceInfo findTelephonyTx(AudioManager manager) {
        for(AudioDeviceInfo d:manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS))if(d.getType()==AudioDeviceInfo.TYPE_TELEPHONY)return d;
        return null;
    }
    void start() throws Exception {
        AudioManager manager=context.getSystemService(AudioManager.class);
        AudioDeviceInfo tx=findTelephonyTx(manager);
        try {
            // This ROM maps VOICE_DOWNLINK (3) to HAL incall-rec-downlink.
            // Never fall back to MIC or VOICE_CALL (which includes local uplink).
            AudioRecord.Builder recBuilder=new AudioRecord.Builder();
            if(android.os.Build.VERSION.SDK_INT>=31)recBuilder.setContext(context);
            record=recBuilder.setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(4096,AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT))).build();
            preferredTx=tx;
            openedInCall=manager.getMode()==AudioManager.MODE_IN_CALL;
            try { preferMono=AudioPolicyRoute.prefersMonoIncallMusic(ShellPlatform.dumpAudioPolicy()); } catch(Exception ignored) { preferMono=false; }
            if(tx!=null){
                try {
                    track=openTrackBest(tx,preferMono);
                } catch(Exception openErr) {
                    // DIRECT|INCALL_MUSIC-only ROMs may reject opening a TX track before MODE_IN_CALL
                    // or while HAL is still entering call mode. Keep VOICE_DOWNLINK running and retry in playback().
                    System.err.println("TX initial open deferred: "+openErr);
                    track=null;
                    openedInCall=false;
                }
            } else {
                System.err.println("TX device absent before call; deferring TX open until MODE_IN_CALL");
                track=null;
                openedInCall=false;
            }
            // Start VOICE_DOWNLINK before placeCall/acceptRingingCall, with TX muted.
            // It can capture early media immediately; never substitute a microphone source.
            record.startRecording();running=true;
            capture=new Thread(this::capture,"cellular-downlink");playback=new Thread(this::playback,"cellular-uplink");capture.start();playback.start();
        } catch(Exception e) {stop();throw e;}
    }
    AudioTrack openTrackBest(AudioDeviceInfo tx, boolean firstMono) throws Exception {
        try {
            useMono=firstMono;
            return openTrack(tx,firstMono);
        } catch(Exception firstErr) {
            try {
                useMono=!firstMono;
                return openTrack(tx,!firstMono);
            } catch(Exception secondErr) {
                throw firstErr;
            }
        }
    }
    AudioTrack openTrack(AudioDeviceInfo tx, boolean mono) throws Exception {
        int channelMask=mono?AudioFormat.CHANNEL_OUT_MONO:AudioFormat.CHANNEL_OUT_STEREO;
        int prefillShorts=mono?1600:3200;
        int minBytes=AudioTrack.getMinBufferSize(16000,channelMask,AudioFormat.ENCODING_PCM_16BIT);
        int bufferBytes=Math.max(prefillShorts*2,minBytes>0?minBytes:0);
        AudioTrack result=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000).setChannelMask(channelMask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(bufferBytes).setTransferMode(AudioTrack.MODE_STREAM).build();
        try{
            result.setVolume(0f);
            if(!result.setPreferredDevice(tx))throw new IOException("Telephony TX preference rejected");
            int count=result.write(new short[prefillShorts],0,prefillShorts,AudioTrack.WRITE_NON_BLOCKING);
            if(count<0)throw new IOException("TX prefill failed: "+count);
            result.play();sessionId=result.getAudioSessionId();return result;
        }catch(Exception error){releaseTrack(result);throw error;}
    }
    static void releaseTrack(AudioTrack value){if(value!=null){try{value.setVolume(0f);value.stop();}catch(Exception ignored){}try{value.release();}catch(Exception ignored){}}}
    void accept(byte[] pcm) throws IOException {
        if(!running || pcm.length!=640)throw new IOException("Expected active 20 ms PCM16/16k/mono frame");
        counters.received(pcm);
        if(uplinkDisabled){uplink.clear();counters.dropped();return;}
        if(!uplink.offer(pcm)){uplink.poll();uplink.offer(pcm);counters.dropped();} // discard stale audio, never grow latency
        if(uplinkDisabled)uplink.clear();
    }
    synchronized void degradeUplinkOnly() {
        if(!running || uplinkDisabled)return;
        uplinkDisabled=true;gate="missing-incall-music";uplink.clear();
        releaseTrack(track);track=null;
        System.out.println("TX_UPLINK_DISABLED reason=missing-incall-music session="+sessionId+" output="+output+" flags="+Integer.toHexString(outputFlags)+" reopens="+txReopens);
    }
    void capture() {
        try {
            while(running) {
                byte[] frame=new byte[640];int offset=0;
                while(running && offset<frame.length) {int count=record.read(frame,offset,frame.length-offset,AudioRecord.READ_BLOCKING);if(count<=0)throw new IOException("Downlink read failed: "+count);offset+=count;}
                if(running)downlink.accept(frame);
            }
        } catch(Exception e) {if(running){stop();ended.accept(e.getMessage());}}
    }
    void playback() {
        boolean routed=false,triedAltChannel=false;long profileDeadline=0,nextCheck=0,nextOpen=0;
        try {
            while(running) {
                mode=context.getSystemService(AudioManager.class).getMode();
                // Policy chooses INCALL_MUSIC only while call audio is accessible.
                // A pre-call track remains on ordinary voice_tx even when MODE changes.
                if(mode==AudioManager.MODE_IN_CALL && (!openedInCall || track==null)){
                    gate="waiting-profile";
                    if(profileDeadline==0)profileDeadline=System.currentTimeMillis()+3000;
                    if(System.currentTimeMillis()<nextOpen){Thread.sleep(20);continue;}
                    synchronized(this){
                        if(!running)return;
                        releaseTrack(track);track=null;
                        if(preferredTx==null){
                            preferredTx=findTelephonyTx(context.getSystemService(AudioManager.class));
                        }
                        if(preferredTx==null){
                            if(System.currentTimeMillis()>profileDeadline){
                                degradeUplinkOnly();
                                return;
                            }
                            nextOpen=System.currentTimeMillis()+200;
                            continue;
                        }
                        try {
                            track=openTrackBest(preferredTx,preferMono);
                            openedInCall=true;txReopens++;
                            nextCheck=0;
                        } catch(Exception openErr) {
                            System.err.println("TX openTrackBest in call failed: "+openErr);
                            if(System.currentTimeMillis()>profileDeadline){
                                degradeUplinkOnly();
                                return;
                            }
                            nextOpen=System.currentTimeMillis()+200;
                            continue;
                        }
                    }
                }
                if(track==null){
                    gate="waiting-route";
                    Thread.sleep(5);continue;
                }
                AudioDeviceInfo actual=track.getRoutedDevice();route=actual==null?-1:actual.getType();
                boolean safe=mode==AudioManager.MODE_IN_CALL && route==AudioDeviceInfo.TYPE_TELEPHONY;
                if(!safe){
                    gate="waiting-route";track.setVolume(0f);
                    if(routed)throw new IOException("Telephony TX route or call mode changed");
                    Thread.sleep(5);continue;
                }
                if(!profileVerified){
                    gate="waiting-profile";
                    if(profileDeadline==0)profileDeadline=System.currentTimeMillis()+3000;
                    if(System.currentTimeMillis()>=nextCheck){
                        String dump=ShellPlatform.dumpAudioPolicy();
                        AudioPolicyRoute selected=AudioPolicyRoute.find(dump,sessionId);
                        output=selected.output;outputFlags=selected.flags;
                        boolean incallRouted=AudioPolicyRoute.hasRoutedIncallMusic(dump);
                        // On ROMs where incall_music has no route to TELEPHONY_TX (e.g. Android 14 voice_tx-only XML),
                        // accept active voice_tx directly routed to AUDIO_DEVICE_OUT_TELEPHONY_TX.
                        profileVerified=selected.injectable() || (!incallRouted && selected.active && selected.telephony);
                        nextCheck=System.currentTimeMillis()+100;
                        if(!profileVerified && incallRouted && selected.output>=0 && !selected.incallMusic && !triedAltChannel){
                            triedAltChannel=true;
                            boolean altMono=!useMono;
                            synchronized(this){
                                if(!running)return;
                                releaseTrack(track);track=null;
                                try {
                                    useMono=altMono;
                                    track=openTrack(preferredTx,altMono);
                                    txReopens++;
                                } catch(Exception altErr) {
                                    System.err.println("TX alt channel fallback failed: "+altErr);
                                    degradeUplinkOnly();
                                    return;
                                }
                            }
                            profileDeadline=System.currentTimeMillis()+3000;
                            nextCheck=0;
                            System.out.println("TX_CHANNEL_FALLBACK mono="+altMono+" prevOutput="+output+" prevFlags="+Integer.toHexString(outputFlags)+" session="+sessionId);
                            continue;
                        }
                        if(profileVerified)System.out.println("TX_PROFILE session="+sessionId+" output="+output+" flags="+Integer.toHexString(outputFlags)+" mono="+useMono+" incallRouted="+incallRouted+" reopens="+txReopens);
                    }
                    if(!profileVerified){if(System.currentTimeMillis()>profileDeadline){degradeUplinkOnly();return;}Thread.sleep(10);continue;}
                }
                routed=true;gate=answered.getAsBoolean()?"open":"waiting-active";track.setVolume(answered.getAsBoolean()?0.65f:0f);
                byte[] bytes=uplink.poll(20,java.util.concurrent.TimeUnit.MILLISECONDS);
                boolean mono=useMono;
                short[] samples=new short[mono?320:640];boolean injected=bytes!=null && answered.getAsBoolean();
                if(injected){
                    for(int i=0;i<320;i++){
                        short s=(short)((bytes[2*i]&255)|(bytes[2*i+1]<<8));
                        if(mono)samples[i]=s;
                        else samples[2*i]=samples[2*i+1]=s;
                    }
                }
                int offset=0;while(running && offset<samples.length){int count=track.write(samples,offset,samples.length-offset,AudioTrack.WRITE_BLOCKING);if(count<=0)throw new IOException("Uplink write failed: "+count);offset+=count;}
                if(running && injected)counters.written(bytes);
            }
        } catch(Exception e) {if(running){stop();ended.accept(e.getMessage());}}
    }
    synchronized void stop() {
        running=false;uplinkDisabled=true;gate="stopped";uplink.clear();
        if(record!=null){try{record.stop();}catch(Exception ignored){}try{record.release();}catch(Exception ignored){}record=null;}
        releaseTrack(track);track=null;
    }
}
