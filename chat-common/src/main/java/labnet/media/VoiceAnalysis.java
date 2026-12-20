package labnet.media;

/** Bounded PCM processing for playback. Input samples are signed 16-bit little-endian interleaved. */
public final class VoiceAnalysis {
    /** Prevents construction of this audio analysis utility. */
    private VoiceAnalysis() {}
    /** Measures peak levels across the requested waveform buckets for mono or stereo PCM data. */
    public static double[] waveform(byte[] pcm,int channels,int buckets){
        if(channels<1||channels>2||buckets<1||buckets>256||pcm.length%(channels*2)!=0)throw new IllegalArgumentException();
        double[] peaks=new double[buckets];int frames=pcm.length/(channels*2);
        for(int i=0;i<frames;i++)for(int ch=0;ch<channels;ch++){
            int at=(i*channels+ch)*2;int sample=(short)((pcm[at]&255)|(pcm[at+1]<<8));
            int bucket=(int)((long)i*buckets/frames);peaks[bucket]=Math.max(peaks[bucket],Math.abs(sample)/32768.0);
        }return peaks;
    }
    /** Resamples PCM at the requested playback rate while preserving channel alignment. */
    public static byte[] speed(byte[] pcm,int channels,double rate){
        if(channels<1||channels>2||!Double.isFinite(rate)||rate<0.5||rate>2.0||pcm.length%(channels*2)!=0||pcm.length>32*1024*1024)throw new IllegalArgumentException();
        if(rate==1)return pcm.clone();int frames=pcm.length/(channels*2),outFrames=(int)Math.round(frames/rate);
        byte[] out=new byte[outFrames*channels*2];
        for(int i=0;i<outFrames;i++){
            double at=Math.min(frames-1,i*rate);int left=(int)at,right=Math.min(left+1,frames-1);double frac=at-left;
            for(int ch=0;ch<channels;ch++){
                int a=(left*channels+ch)*2,b=(right*channels+ch)*2,j=(i*channels+ch)*2;
                int x=(short)((pcm[a]&255)|(pcm[a+1]<<8)),y=(short)((pcm[b]&255)|(pcm[b+1]<<8));int sample=(int)Math.round(x+(y-x)*frac);
                out[j]=(byte)sample;out[j+1]=(byte)(sample>>8);
            }
        }return out;
    }
}
