package dk.svale.ime;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/** A single 24-unit icon set for key faces, toolbar shortcuts and panel buttons. */
final class Glyph extends Drawable {
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path=new Path();
    private final String name;
    private final int size,color;
    private int alpha=255;

    Glyph(String name,int size,int color){
        this.name=name;this.size=size;this.color=color;
        p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);
        setBounds(0,0,size,size);
    }
    @Override public int getIntrinsicWidth(){return size;}
    @Override public int getIntrinsicHeight(){return size;}
    @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    @Override public void setAlpha(int a){alpha=a;invalidateSelf();}
    @Override public void setColorFilter(ColorFilter f){p.setColorFilter(f);invalidateSelf();}
    @Override public void draw(Canvas c){
        Rect r=getBounds();
        draw(c,name,r.exactCenterX(),r.exactCenterY(),Math.min(r.width(),r.height()),color);
    }

    void draw(Canvas c,String icon,float cx,float cy,float width,int tint){
        c.save();c.translate(cx,cy);c.scale(width/24f,width/24f);
        p.setColor(tint);p.setAlpha(Color.alpha(tint)*alpha/255);
        p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(1.8f);path.rewind();
        switch(icon){
            case "prefs":
                for(int i=0;i<3;i++){
                    float a=6*i-6,b=i==1?4:-3;
                    c.drawLine(-9,a,b-2,a,p);c.drawLine(b+2,a,9,a,p);c.drawCircle(b,a,2,p);
                }
                break;
            case "tools":
                c.drawRoundRect(-9,-9,-2,-2,1.8f,1.8f,p);
                c.drawRoundRect(-9,2,-2,9,1.8f,1.8f,p);
                c.drawRoundRect(2,2,9,9,1.8f,1.8f,p);
                c.drawRoundRect(2,-9,9,-2,1.8f,1.8f,p);break;
            case "keyboard":
                c.drawRoundRect(-10,-7.5f,10,7.5f,2,2,p);
                for(int i=-6;i<=6;i+=4){c.drawPoint(i,-3.5f,p);c.drawPoint(i,0,p);}
                c.drawLine(-4,4,4,4,p);break;
            case "onehand":
                c.drawRoundRect(-9,-9,9,9,2.4f,2.4f,p);
                c.drawRoundRect(-6,-1,6,6,1.2f,1.2f,p);
                c.drawLine(1,-5,5,-5,p);break;
            case "expand":case "dock_expand":
                path.moveTo(-8,-2);path.lineTo(-8,-8);path.lineTo(-2,-8);
                path.moveTo(-8,-8);path.lineTo(-2,-2);
                path.moveTo(8,2);path.lineTo(8,8);path.lineTo(2,8);
                path.moveTo(8,8);path.lineTo(2,2);break;
            case "gesture":
                path.moveTo(-9,4);path.cubicTo(1,-21,5,21,-4,7);path.quadTo(-8,0,6,-5);
                c.drawCircle(8,-6,2.1f,p);break;
            case "practice":
                c.drawRoundRect(-10,-9,10,6,3,3,p);
                path.moveTo(-6,6);path.lineTo(-6,10);path.lineTo(-1,6);
                for(int i=-5;i<=5;i+=5)c.drawPoint(i,-1.5f,p);
                break;
            case "back":
                path.moveTo(-1,-7);path.lineTo(-8,0);path.lineTo(-1,7);c.drawLine(-8,0,9,0,p);break;
            case "edit":
                path.moveTo(-4,-8);path.lineTo(-6,-8);path.quadTo(-8,-8,-8,-6);
                path.lineTo(-8,8);path.quadTo(-8,10,-6,10);path.lineTo(6,10);
                path.quadTo(8,10,8,8);path.lineTo(8,-6);path.quadTo(8,-8,6,-8);path.lineTo(4,-8);
                c.drawRoundRect(-4,-10,4,-5,1.6f,1.6f,p);
                c.drawLine(-4,0,4,0,p);c.drawLine(-4,5,1,5,p);break;
            case "voice":
                c.drawRoundRect(-3,-10,3,2,3,3,p);c.drawArc(-7,-8,7,6,0,180,false,p);
                c.drawLine(0,6,0,10,p);c.drawLine(-4,10,4,10,p);break;
            case "undo":
                path.moveTo(-4,-9);path.lineTo(-9,-4);path.lineTo(-4,1);path.moveTo(-9,-4);path.lineTo(3,-4);
                path.cubicTo(11,-4,11,7,3,7);path.lineTo(-3,7);break;
            case "mode":
                c.drawCircle(0,0,9,p);c.drawOval(-4,-9,4,9,p);c.drawLine(-9,0,9,0,p);break;
            case "shift":case "upper":case "caps":
                path.moveTo(-9,1);path.lineTo(0,-8);path.lineTo(9,1);path.lineTo(4,1);
                path.lineTo(4,7);path.lineTo(-4,7);path.lineTo(-4,1);path.close();
                if(icon.equals("caps"))c.drawLine(-5,10,5,10,p);
                if(!icon.equals("shift"))p.setStyle(Paint.Style.FILL_AND_STROKE);
                break;
            case "del":
                path.moveTo(-11,0);path.lineTo(-5,-7);path.lineTo(8,-7);path.quadTo(10,-7,10,-5);
                path.lineTo(10,5);path.quadTo(10,7,8,7);path.lineTo(-5,7);path.close();
                path.moveTo(-1,-3);path.lineTo(5,3);path.moveTo(-1,3);path.lineTo(5,-3);break;
            case "emoji":case "cat_smiley":
                c.drawCircle(0,0,9,p);c.drawArc(-5,-5,5,5,30,120,false,p);
                c.drawPoint(-3,-2,p);c.drawPoint(3,-2,p);break;
            case "cat_recent":
                c.drawCircle(0,0,8.5f,p);
                path.moveTo(0,-4.5f);path.lineTo(0,0.5f);path.lineTo(3.5f,2.5f);break;
            case "cat_people":
                c.drawCircle(0,-4.5f,3.6f,p);
                path.moveTo(-7.5f,8.5f);path.quadTo(-7.5f,2,0,2);path.quadTo(7.5f,2,7.5f,8.5f);break;
            case "cat_nature":
                path.moveTo(-7,7);path.cubicTo(-7,-5,1,-9,8,-8);
                path.cubicTo(8,2,3,8,-7,7);
                c.drawLine(-7,7,2,-2,p);break;
            case "cat_food":
                path.moveTo(-7,-3);path.lineTo(5,-3);path.lineTo(4,6);path.quadTo(3.5f,8.5f,1,8.5f);
                path.lineTo(-3,8.5f);path.quadTo(-5.5f,8.5f,-6,6);path.close();
                c.drawArc(2,-2,9,4,-90,180,false,p);
                c.drawLine(-3,-7,-3,-5,p);c.drawLine(1,-8,1,-5,p);break;
            case "cat_travel":
                path.moveTo(-8,2);path.lineTo(-6,-4);path.lineTo(6,-4);path.lineTo(8,2);
                path.lineTo(9,2);path.lineTo(9,6);path.lineTo(-9,6);path.lineTo(-9,2);path.close();
                c.drawCircle(-5,6.5f,2,p);c.drawCircle(5,6.5f,2,p);break;
            case "cat_activity":
                c.drawCircle(0,0,8.5f,p);
                c.drawArc(-9,-4,0,4,-60,120,false,p);
                c.drawArc(0,-4,9,4,120,120,false,p);
                c.drawLine(0,-8.5f,0,8.5f,p);break;
            case "cat_objects":
                c.drawArc(-6.5f,-9,6.5f,4,135,270,false,p);
                c.drawLine(-3.5f,4.5f,3.5f,4.5f,p);
                c.drawLine(-3,7.5f,3,7.5f,p);
                c.drawLine(-1.5f,10,1.5f,10,p);break;
            case "cat_symbols":
                c.drawLine(-3,-8,-5,8,p);c.drawLine(5,-8,3,8,p);
                c.drawLine(-8,-3,8,-3,p);c.drawLine(-8,3,8,3,p);break;
            case "cat_flags":
                c.drawLine(-6,-9,-6,9,p);
                path.moveTo(-6,-8);path.lineTo(7,-4);path.lineTo(-6,1);break;
            case "select":
                path.moveTo(-6,-8);path.lineTo(-8,-8);path.lineTo(-8,8);path.lineTo(-6,8);
                path.moveTo(6,-8);path.lineTo(8,-8);path.lineTo(8,8);path.lineTo(6,8);
                c.drawLine(-3,0,3,0,p);break;
            case "search":c.drawCircle(-2,-2,6.8f,p);c.drawLine(3,3,9,9,p);break;
            case "proof":
                path.moveTo(-10,1);path.lineTo(-6,-9);path.lineTo(-2,1);
                c.drawLine(-8,-2,-4,-2,p);c.drawLine(1,-7,9,-7,p);c.drawLine(1,-3,6,-3,p);
                path.moveTo(-3,6);path.lineTo(1,10);path.lineTo(10,1);break;
            case "translate":
                c.drawLine(-10,-6,3,-6,p);c.drawLine(-4,-9,-4,-6,p);
                path.moveTo(0,-6);path.quadTo(-1,1,-9,5);path.moveTo(-7,-3);path.quadTo(-5,1,-1,3);
                path.moveTo(1,9);path.lineTo(5,-2);path.lineTo(10,9);c.drawLine(3,5,8,5,p);break;
            case "stickers":
                path.moveTo(9,2);path.lineTo(9,-5);path.quadTo(9,-9,5,-9);path.lineTo(-5,-9);
                path.quadTo(-9,-9,-9,-5);path.lineTo(-9,5);path.quadTo(-9,9,-5,9);path.lineTo(2,9);path.close();
                path.moveTo(2,9);path.lineTo(2,5);path.quadTo(2,2,5,2);path.lineTo(9,2);
                path.moveTo(-4,-1);path.lineTo(1,-5);path.lineTo(1,-1);path.lineTo(-4,3);path.close();break;
            case "lock":
                c.drawRoundRect(-7,-1,7,10,2,2,p);
                path.moveTo(-5,-1);path.lineTo(-5,-5);path.cubicTo(-5,-11,5,-11,5,-5);path.lineTo(5,-1);
                c.drawLine(0,3,0,6,p);break;
            case "more":
                p.setStyle(Paint.Style.FILL);
                for(int i=-1;i<=1;i++)c.drawCircle(i*7,0,1.7f,p);
                break;
            case "close":c.drawLine(-6,-6,6,6,p);c.drawLine(-6,6,6,-6,p);break;
            case "right":case "left":case "up":case "down":
                if(icon.equals("left"))c.rotate(180);
                else if(icon.equals("up"))c.rotate(-90);
                else if(icon.equals("down"))c.rotate(90);
                path.moveTo(-3,-6);path.lineTo(3,0);path.lineTo(-3,6);break;
            case "done":path.moveTo(-8,0);path.lineTo(-2,6);path.lineTo(8,-6);break;
            case "send":
                path.moveTo(-9,-8);path.lineTo(10,0);path.lineTo(-9,8);path.lineTo(-6,0);path.close();
                c.drawLine(-6,0,9,0,p);break;
            case "prev":case "next":case "go":
                if(icon.equals("prev"))c.rotate(180);
                if(!icon.equals("go")){c.translate(-2,0);c.drawLine(11,-7,11,7,p);}
                c.drawLine(-8,0,7,0,p);path.moveTo(1,-6);path.lineTo(7,0);path.lineTo(1,6);break;
            case "return":
                path.moveTo(8,-6);path.lineTo(8,2);path.lineTo(-9,2);path.lineTo(-4,-3);
                path.moveTo(-9,2);path.lineTo(-4,7);break;
        }
        c.drawPath(path,p);c.restore();
    }
}
