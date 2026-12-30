package com.yinetsu.studio.effects;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import java.util.Random;

/**
 * Procedural overlay effects renderer. Reuses its Paint and particle buffers
 * between frames to avoid allocating objects in the animation loop.
 */
public final class EffectRenderer {
    public static final class Config {
        public int accent;
        public float intensity=1f, motion=1f;
        public boolean particles=true, mesh=true, grid=true, scanline=true;
        public boolean aurora=true, orbit=false, spectrum=false;
    }

    private static final int PARTICLE_COUNT=64;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] x=new float[PARTICLE_COUNT], y=new float[PARTICLE_COUNT];
    private final float[] speed=new float[PARTICLE_COUNT], radius=new float[PARTICLE_COUNT];
    private final Random random=new Random(0x59494e45L);
    private long frame;
    private long previousNanos;

    public EffectRenderer() {
        for(int i=0;i<PARTICLE_COUNT;i++) {
            x[i]=random.nextFloat(); y[i]=random.nextFloat();
            speed[i]=.035f+random.nextFloat()*.11f;
            radius[i]=.7f+random.nextFloat()*1.5f;
        }
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    public void reset() { frame=0; previousNanos=0; }

    public void draw(Canvas canvas, int width, int height, Config c, float density, boolean reducedMotion) {
        if(canvas==null||c==null||width<=0||height<=0) return;
        float dt=deltaSeconds(reducedMotion);
        float time=frame/60f;
        float power=EffectMath.clamp(c.intensity,0f,1.5f);
        int accent=c.accent;
        if(c.aurora) drawAurora(canvas,width,height,accent,time,power);
        if(c.grid) drawGrid(canvas,width,height,accent,density,power);
        if(c.scanline) drawScanline(canvas,width,height,accent,time,density,power);
        if(c.particles) updateAndDrawParticles(canvas,width,height,accent,dt,density,power);
        if(c.mesh&&c.particles) drawMesh(canvas,width,height,accent,density,power);
        if(c.orbit) drawOrbit(canvas,width,height,accent,time,density,power);
        if(c.spectrum) drawSpectrum(canvas,width,height,accent,time,density,power);
        frame++;
    }

    private float deltaSeconds(boolean reduced) {
        long now=System.nanoTime();
        float dt=previousNanos==0?1f/60f:(now-previousNanos)/1_000_000_000f;
        previousNanos=now;
        return EffectMath.clamp(dt,0f,reduced?.035f:.06f);
    }

    private void drawAurora(Canvas canvas,int w,int h,int accent,float t,float power) {
        float cx=w*(.45f+.18f*(float)Math.sin(t*.23f));
        float cy=h*(.32f+.12f*(float)Math.cos(t*.19f));
        paint.setShader(new LinearGradient(cx-w*.4f,cy-h*.2f,cx+w*.45f,cy+h*.65f,
            new int[]{EffectMath.withAlpha(accent,(int)(25*power)),0x00000000,
                EffectMath.withAlpha(0xff5a78bd,(int)(17*power))},null,Shader.TileMode.CLAMP));
        canvas.drawRect(0,0,w,h,paint);
        paint.setShader(null);
    }

    private void drawGrid(Canvas canvas,int w,int h,int accent,float d,float power) {
        paint.setShader(null); paint.setColor(accent); paint.setAlpha((int)(15*power));
        paint.setStrokeWidth(Math.max(1f,d));
        float step=34f*d;
        for(float gx=step;gx<w;gx+=step) canvas.drawLine(gx,0,gx,h,paint);
        for(float gy=step;gy<h;gy+=step) canvas.drawLine(0,gy,w,gy,paint);
    }

    private void drawScanline(Canvas canvas,int w,int h,int accent,float t,float d,float power) {
        float y=EffectMath.wrap(t*42f*d,-22f*d,h+22f*d);
        paint.setShader(null); paint.setColor(accent); paint.setAlpha((int)(12*power));
        canvas.drawRect(0,y-9*d,w,y+9*d,paint);
        paint.setAlpha((int)(55*power)); paint.setStrokeWidth(1.1f*d);
        canvas.drawLine(0,y,w,y,paint);
    }

    private void updateAndDrawParticles(Canvas canvas,int w,int h,int accent,float dt,float d,float power) {
        paint.setShader(null); paint.setColor(accent);
        for(int i=0;i<PARTICLE_COUNT;i++) {
            y[i]-=speed[i]*dt*.85f;
            x[i]+=(float)Math.sin(frame*.013f+i*1.7f)*dt*.012f;
            if(y[i]<-.025f) { y[i]=1.025f; x[i]=random.nextFloat(); }
            if(x[i]<-.02f)x[i]=1.02f; else if(x[i]>1.02f)x[i]=-.02f;
            paint.setAlpha((int)((24+42*EffectMath.pulse((float)frame*.017f,1f,i)) * power));
            canvas.drawCircle(x[i]*w,y[i]*h,Math.max(.7f,radius[i]*d),paint);
        }
    }

    private void drawMesh(Canvas canvas,int w,int h,int accent,float d,float power) {
        float limit=78f*d, limit2=limit*limit;
        paint.setShader(null); paint.setColor(accent); paint.setStrokeWidth(.65f*d);
        for(int i=0;i<PARTICLE_COUNT;i++) for(int j=i+1;j<PARTICLE_COUNT;j++) {
            float dx=(x[i]-x[j])*w,dy=(y[i]-y[j])*h,dist=dx*dx+dy*dy;
            if(dist<limit2) {
                paint.setAlpha((int)(20*(1f-dist/limit2)*power));
                canvas.drawLine(x[i]*w,y[i]*h,x[j]*w,y[j]*h,paint);
            }
        }
    }

    private void drawOrbit(Canvas canvas,int w,int h,int accent,float t,float d,float power) {
        float cx=w*.82f,cy=h*.22f,r=(29f+(float)Math.sin(t*1.6f)*4f)*d;
        paint.setShader(null); paint.setStyle(Paint.Style.STROKE); paint.setColor(accent);
        paint.setStrokeWidth(1f*d); paint.setAlpha((int)(36*power));
        canvas.drawCircle(cx,cy,r,paint); canvas.drawCircle(cx,cy,r+11*d,paint);
        float a=t*1.8f;
        paint.setStyle(Paint.Style.FILL); paint.setAlpha((int)(150*power));
        canvas.drawCircle(cx+(float)Math.cos(a)*r,cy+(float)Math.sin(a)*r,2*d,paint);
    }

    private void drawSpectrum(Canvas canvas,int w,int h,int accent,float t,float d,float power) {
        int count=32; float slot=(float)w/count, bar=slot*.48f;
        paint.setShader(null); paint.setColor(accent); paint.setStyle(Paint.Style.FILL);
        for(int i=0;i<count;i++) {
            float a=(float)Math.abs(Math.sin(t*2.2f+i*.49f));
            float b=(float)Math.abs(Math.cos(t*.73f-i*.21f));
            float height=(3f+23f*a*b)*d*power;
            float left=i*slot+(slot-bar)*.5f, bottom=h-7*d;
            paint.setAlpha((int)(60+100*a));
            canvas.drawRoundRect(left,bottom-height,left+bar,bottom,bar*.5f,bar*.5f,paint);
        }
    }
}
