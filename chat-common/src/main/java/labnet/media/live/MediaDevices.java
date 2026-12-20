package labnet.media.live;

import javax.sound.sampled.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;

/** Local device inventory only. No capture is started by discovery. */
public final class MediaDevices {
    /** Prevents construction of this device discovery utility. */
    private MediaDevices(){}
    static final AudioFormat FORMAT=new AudioFormat(16000,16,1,true,false);
    public record AudioDevice(String label,Mixer.Info mixer){
        /** Displays the audio device label in selection controls. */
        @Override public String toString(){return label;}}
    public record CameraDevice(String label,String input){
        /** Displays the camera label in selection controls. */
        @Override public String toString(){return label;}}
    public record Inventory(List<AudioDevice> microphones,List<AudioDevice> speakers,List<CameraDevice> cameras,String cameraStatus){}
    /** Checks whether the operating system uses the Windows capture path. */
    public static boolean windows(){return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");}
    /** Resolves the configured FFmpeg executable or uses the default command. */
    public static String ffmpeg(){String value=System.getenv("PMS_FFMPEG");return value==null||value.isBlank()?"ffmpeg":value;}
    private static final List<AudioFormat> AUDIO_FORMATS=List.of(FORMAT,
        new AudioFormat(48000,16,1,true,false),new AudioFormat(44100,16,1,true,false),new AudioFormat(32000,16,1,true,false),
        new AudioFormat(48000,16,2,true,false),new AudioFormat(44100,16,2,true,false),new AudioFormat(16000,16,2,true,false),new AudioFormat(32000,16,2,true,false));
    /** Lists capture devices for input mode or playback devices for output mode. */
    private static List<AudioDevice> audio(boolean input){var result=new ArrayList<AudioDevice>();result.add(new AudioDevice("System default",null));
        Class<? extends DataLine> type=input?TargetDataLine.class:SourceDataLine.class;
        for(var info:AudioSystem.getMixerInfo()){try{if(AUDIO_FORMATS.stream().anyMatch(format->AudioSystem.getMixer(info).isLineSupported(new DataLine.Info(type,format))))result.add(new AudioDevice(info.getName()+" — "+info.getDescription(),info));}catch(RuntimeException ignored){}}
        return List.copyOf(result);
    }
    /** Opens an audio capture line for microphone d. */
    static TargetDataLine microphone(AudioDevice d)throws LineUnavailableException{return open(d,TargetDataLine.class);}
    /** Opens an audio playback line for speaker d. */
    static SourceDataLine speaker(AudioDevice d)throws LineUnavailableException{return open(d,SourceDataLine.class);}
    /** Tries supported formats for the requested line type on device, closing unsuccessful lines. */
    private static <T extends DataLine> T open(AudioDevice device,Class<T> type)throws LineUnavailableException{
        for(var format:AUDIO_FORMATS){T line=null;boolean success=false;try{var info=new DataLine.Info(type,format);line=type.cast(device.mixer()==null?AudioSystem.getLine(info):AudioSystem.getMixer(device.mixer()).getLine(info));
            int buffer=(int)format.getSampleRate()/50*format.getFrameSize()*4;
            if(line instanceof TargetDataLine input)input.open(format,buffer);else if(line instanceof SourceDataLine output)output.open(format,buffer);
            success=true;return line;
        }catch(LineUnavailableException|IllegalArgumentException ex){/* Try another compatible PCM format. */}finally{if(!success&&line!=null)line.close();}}
        throw new LineUnavailableException("No supported audio format available");
    }
    /** Converts a 20 ms little-endian PCM input block from the supplied source rate and channel count to the
     * requested output format. */
    public static byte[] convertPcm(byte[] input,int inRate,int inChannels,int outRate,int outChannels){
        int inFrames=inRate/50,outFrames=outRate/50;
        if(inRate%50!=0||outRate%50!=0||inFrames<=0||outFrames<=0||(inChannels!=1&&inChannels!=2)||(outChannels!=1&&outChannels!=2)||input.length!=inFrames*inChannels*2)throw new IllegalArgumentException("Invalid PCM block");
        if(inRate==outRate&&inChannels==outChannels)return input;
        byte[] result=new byte[outFrames*outChannels*2];
        for(int i=0;i<outFrames;i++){
            // Average source samples over each downsampling interval; interpolate when upsampling.
            int value;double at=(double)i*inFrames/outFrames;
            if(inFrames>=outFrames){int from=(int)at,to=Math.max(from+1,(int)((double)(i+1)*inFrames/outFrames));long sum=0;for(int j=from;j<to;j++)sum+=mono(input,j,inChannels);value=(int)(sum/(to-from));}
            else{int left=(int)at,right=Math.min(left+1,inFrames-1);double frac=at-left;value=(int)Math.round(mono(input,left,inChannels)*(1-frac)+mono(input,right,inChannels)*frac);}
            for(int ch=0;ch<outChannels;ch++){int index=(i*outChannels+ch)*2;result[index]=(byte)value;result[index+1]=(byte)(value>>8);}
        }return result;
    }
    /** Reads one PCM frame from input and mixes its channels into a mono sample. */
    private static int mono(byte[] input,int frame,int channels){int index=frame*channels*2;int left=(short)((input[index]&255)|(input[index+1]<<8));if(channels==1)return left;int right=(short)((input[index+2]&255)|(input[index+3]<<8));return (left+right)/2;}
    /** Enumerates audio devices and optionally probes cameras when includeCamera is true. */
    public static Inventory discover(boolean includeCamera){var microphones=audio(true);var speakers=audio(false);var cameras=new ArrayList<CameraDevice>();String status="Camera not needed for audio call";
        if(includeCamera){try{if(windows()){String text=probe(List.of(ffmpeg(),"-hide_banner","-list_devices","true","-f","dshow","-i","dummy"));cameras.addAll(parseDirectShow(text));}
            else if(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux")){probe(List.of(ffmpeg(),"-version"));try(var files=Files.list(Path.of("/dev"))){files.filter(p->p.getFileName().toString().matches("video[0-9]+")).sorted().forEach(p->cameras.add(new CameraDevice(p.toString(),p.toString())));}}
            else throw new IOException("Camera discovery is supported on Windows and Linux only.");
            String override=System.getenv("PMS_CAMERA_DEVICE");if(override!=null&&!override.isBlank()&&cameras.stream().noneMatch(c->c.input().equals(override)))cameras.add(new CameraDevice(override+" (configured)",override));
            status=cameras.isEmpty()?"No camera detected. Connect one and refresh devices.":cameras.size()+" camera(s) available";
        }catch(Exception ex){status="Camera discovery failed. Check FFmpeg installation and PATH. "+Objects.toString(ex.getMessage(),"");}}
        return new Inventory(microphones,speakers,List.copyOf(cameras),status);
    }
    /** Extracts distinct camera devices from FFmpeg DirectShow listing text. */
    public static List<CameraDevice> parseDirectShow(String text){var result=new LinkedHashMap<String,CameraDevice>();var pattern=Pattern.compile("\\\"([^\\\"\\r\\n]+)\\\"\\s*\\(video\\)",Pattern.CASE_INSENSITIVE);var m=pattern.matcher(text);while(m.find()){String name=m.group(1);result.putIfAbsent(name,new CameraDevice(name,name));}return List.copyOf(result.values());}
    /** Runs the discovery command in args and collects its combined output within a time limit. */
    private static String probe(List<String> args)throws IOException,InterruptedException{Process p=new ProcessBuilder(args).redirectErrorStream(true).start();var out=new ByteArrayOutputStream();Thread reader=Thread.ofVirtual().start(()->{try(var in=p.getInputStream()){byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1)if(out.size()<256*1024)out.write(b,0,Math.min(n,256*1024-out.size()));}catch(IOException ignored){}});
        try{if(!p.waitFor(5,TimeUnit.SECONDS))throw new IOException("Device scan timed out.");reader.join(1000);if(reader.isAlive())throw new IOException("Device scan output timed out.");return out.toString(StandardCharsets.UTF_8);}finally{if(p.isAlive())p.destroyForcibly();}}
    /** Builds the FFmpeg command for device with quality, rotation and mirror settings. */
    public static List<String> cameraCommand(CameraDevice device,boolean low,int rotation,boolean mirror){String filter=switch(rotation){case 90->"transpose=clock,";case 180->"hflip,vflip,";case 270->"transpose=cclock,";default->"";};if(mirror)filter+="hflip,";filter+=(low?"scale=160:120":"scale=320:240")+":force_original_aspect_ratio=decrease,pad="+(low?"160:120":"320:240")+":(ow-iw)/2:(oh-ih)/2,setsar=1";
        return List.of(ffmpeg(),"-hide_banner","-nostdin","-loglevel","error","-f",windows()?"dshow":"v4l2","-i",windows()?"video="+device.input():device.input(),"-an","-vf",filter,"-r",low?"5":"8","-c:v","mjpeg","-q:v",low?"10":"7","-f","image2pipe","pipe:1");}
}
