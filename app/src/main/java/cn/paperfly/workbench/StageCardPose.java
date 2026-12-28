package cn.paperfly.workbench;

import android.view.View;

/** View transforms only; does not explicitly allocate bitmaps, layers, Surfaces or displays. */
final class StageCardPose {
    private final StageLayout.CardPose pose=new StageLayout.CardPose();
    private boolean fitAspect;
    private float fittedX,fittedY,fittedWidth,fittedHeight;
    /** NF 虚拟屏固定规格与 Stage 卡片比例不一致时，等比居中（fitCenter）而不是分别拉伸 X/Y。 */
    void setFitAspect(boolean fit){fitAspect=fit;}
    float fittedX(){return fittedX;}
    float fittedY(){return fittedY;}
    float fittedWidth(){return fittedWidth;}
    float fittedHeight(){return fittedHeight;}
    private void fit(float x,float y,float width,float height,int canvasWidth,int canvasHeight){
        if(fitAspect&&canvasWidth>0&&canvasHeight>0&&width>0&&height>0){
            float scale=Math.min(width/canvasWidth,height/canvasHeight);
            fittedWidth=canvasWidth*scale;
            fittedHeight=canvasHeight*scale;
            fittedX=x+(width-fittedWidth)*.5f;
            fittedY=y+(height-fittedHeight)*.5f;
        }else{
            fittedX=x;fittedY=y;fittedWidth=width;fittedHeight=height;
        }
    }
    /** Displayed size is independent of the app buffer while a pane closes or resizes. */
    void applyWindow(View view,float x,float y,float width,float height,int canvasWidth,int canvasHeight,float yaw,float horizon){
        applyWindow(view,x,y,width,height,canvasWidth,canvasHeight,yaw,horizon,width,yaw<0?x+width:x);
    }
    void applyWindow(View view,float x,float y,float width,float height,int canvasWidth,int canvasHeight,float yaw,float horizon,float groupWidth,float groupPivotX){
        fit(x,y,width,height,canvasWidth,canvasHeight);
        pose.setShared(fittedX,fittedY,fittedWidth/canvasWidth,fittedHeight/canvasHeight,canvasWidth,yaw,horizon,groupWidth,groupPivotX);
        apply(view);
    }
    void applyHorizontalWindow(View view,float x,float y,float width,float height,int canvasWidth,int canvasHeight,float pitch,float centerX){
        applyHorizontalWindow(view,x,y,width,height,canvasWidth,canvasHeight,pitch,centerX,height,pitch>0?y+height:y);
    }
    void applyHorizontalWindow(View view,float x,float y,float width,float height,int canvasWidth,int canvasHeight,float pitch,float centerX,float groupHeight,float groupPivotY){
        fit(x,y,width,height,canvasWidth,canvasHeight);
        pose.setSharedHorizontal(fittedX,fittedY,fittedWidth/canvasWidth,fittedHeight/canvasHeight,pitch,centerX,groupHeight,groupPivotY);
        apply(view);
    }
    /** Live split preview changes both edges immediately without replacing the live texture. */
    void applyBounds(View view,float x,float y,float width,float height,int canvasWidth,int canvasHeight){
        fit(x,y,width,height,canvasWidth,canvasHeight);
        view.setPivotX(0);view.setPivotY(0);view.setRotationX(0);view.setRotationY(0);
        view.setTranslationX(fittedX);view.setTranslationY(fittedY);
        view.setScaleX(fittedWidth/canvasWidth);view.setScaleY(fittedHeight/canvasHeight);
    }
    void apply(View view,float x,float y,float scale,int canvasWidth,float yaw,float horizon){
        pose.set(x,y,scale,canvasWidth,yaw,horizon);
        apply(view);
    }
    void applyHorizontal(View view,float x,float y,float scale,int canvasHeight,float pitch,float centerX){
        pose.setHorizontal(x,y,scale,scale,canvasHeight,pitch,centerX);
        apply(view);
    }
    private void apply(View view){
        view.setPivotX(pose.pivotX);view.setPivotY(pose.pivotY);
        // View normalises by densityDpi; Android's 3D camera uses 72 coordinate units per inch.
        view.setCameraDistance(pose.cameraDistance*view.getResources().getDisplayMetrics().densityDpi/72f);
        view.setTranslationX(pose.translationX);view.setTranslationY(pose.translationY);
        view.setScaleX(pose.scale);view.setScaleY(pose.scaleY);
        view.setRotationX(pose.pitch);view.setRotationY(pose.yaw);
    }
}
