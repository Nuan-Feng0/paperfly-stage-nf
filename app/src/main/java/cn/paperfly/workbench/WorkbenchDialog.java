package cn.paperfly.workbench;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Insets;
import android.graphics.Rect;
import android.view.*;
import android.widget.*;

/** Bounded menu/form surface, preserving the host's Dialog focus and back handling contract. */
final class WorkbenchDialog extends Dialog {
    final LinearLayout body;
    private final Activity activity;
    private final Panel panel;
    private final LinearLayout heading, words, footer;
    private final int preferredWidth;
    private final boolean overlay;
    private TextView subtitleView;
    private View anchor;
    private boolean centerAnchor;
    private boolean ignoreImeResize;
    private HostModalSurface hostSurface;
    android.content.DialogInterface.OnDismissListener dismissed;
    WorkbenchDialog(Activity activity,String title,String subtitle,int widthDp){
        this(activity,activity,title,subtitle,widthDp,false);
    }
    static WorkbenchDialog overlay(Context context,String title,String subtitle,int widthDp){
        WorkbenchDialog dialog=new WorkbenchDialog(null,context,title,subtitle,widthDp,true);
        dialog.panel.setBackground(WorkbenchUi.overlayPanel(context,22));
        return dialog;
    }
    private WorkbenchDialog(Activity activity,Context context,String title,String subtitle,int widthDp,boolean overlay){
        super(context,R.style.WorkbenchDialogTheme);this.activity=activity;this.overlay=overlay;preferredWidth=widthDp;requestWindowFeature(Window.FEATURE_NO_TITLE);
        Context c=getContext();panel=new Panel(c);panel.setAccessibilityPaneTitle(title);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(16),dp(16),dp(16),dp(16));
        panel.setBackground(WorkbenchUi.glass(c,26));panel.setClipToOutline(true);
        heading=new LinearLayout(c);heading.setGravity(Gravity.CENTER_VERTICAL);heading.setPadding(dp(8),0,0,dp(12));
        words=WorkbenchUi.column(c);TextView name=WorkbenchUi.text(c,title,22,WorkbenchUi.INK);name.setTypeface(android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.NORMAL));words.addView(name);
        if(subtitle!=null&&!subtitle.isEmpty()){TextView detail=WorkbenchUi.text(c,subtitle,12,WorkbenchUi.MUTED);detail.setPadding(0,dp(6),dp(4),0);detail.setMaxLines(2);detail.setEllipsize(android.text.TextUtils.TruncateAt.END);subtitleView=detail;words.addView(detail);}
        heading.addView(words,new LinearLayout.LayoutParams(0,-2,1));ImageButton close=WorkbenchUi.iconButton(c,WorkbenchIcon.Kind.CLOSE,"关闭"+title);close.setBackground(WorkbenchUi.touch(c,WorkbenchUi.FIELD,22));close.setOnClickListener(v->dismiss());heading.addView(close,new LinearLayout.LayoutParams(dp(40),dp(40)));panel.addView(heading);
        ScrollView scroll=new ScrollView(c);scroll.setFillViewport(false);scroll.setVerticalScrollBarEnabled(false);body=WorkbenchUi.column(c);scroll.addView(body);panel.addView(scroll,new LinearLayout.LayoutParams(-1,-2,1));
        footer=new LinearLayout(c);footer.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);footer.setPadding(0,dp(14),0,0);footer.setVisibility(View.GONE);panel.addView(footer);
        setContentView(panel);setCanceledOnTouchOutside(true);
        Window window=getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        if(!overlay){window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);window.setDimAmount(.20f);}
        else{window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);window.setDimAmount(0f);}
        window.setElevation(dp(24));window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if(overlay){
            window.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
            window.setGravity(Gravity.CENTER);
        }
        // Contrast comes from the panel and dim layer, not another whole-window blur.
        panel.setOnApplyWindowInsetsListener((v,insets)->{panel.post(this::fit);return insets;});
    }
    WorkbenchDialog anchoredTo(View view){anchor=view;centerAnchor=false;return this;}
    WorkbenchDialog anchoredCenter(View view){anchor=view;centerAnchor=true;return this;}
    WorkbenchDialog panelSurface(){panel.setBackground(WorkbenchUi.panel(getContext(),22));return this;}
    WorkbenchDialog menuSurface(){
        Context c=getContext();
        panel.setBackground(WorkbenchUi.glass(c,24));
        panel.setPadding(dp(14),dp(14),dp(14),dp(14));
        heading.setVisibility(View.GONE);
        footer.setPadding(0,dp(10),0,0);
        return this;
    }
    void compact(){
        panel.setPadding(dp(14),dp(12),dp(14),dp(10));
        heading.setPadding(dp(6),0,0,dp(8));
        footer.setPadding(0,dp(10),0,0);
    }
    void ignoreImeResize(){ignoreImeResize=true;}
    Button action(String label,boolean primary,Runnable action){Button button=WorkbenchUi.button(getContext(),label,primary);LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(48),1);if(footer.getChildCount()>0)lp.leftMargin=dp(10);footer.addView(button,lp);footer.setVisibility(View.VISIBLE);button.setOnClickListener(v->action.run());return button;}
    void runAfterDismiss(Runnable action){dismiss();View decor=activity!=null?activity.getWindow().getDecorView():getWindow().getDecorView();decor.post(action);}
    void row(WorkbenchIcon.Kind icon,String label,String detail,boolean arrow,boolean danger,Runnable action){LinearLayout row=WorkbenchUi.row(getContext(),icon,label,detail,arrow,danger);body.addView(row);row.setOnClickListener(v->runAfterDismiss(action));}
    Switch switchRow(WorkbenchIcon.Kind icon,String label,String detail,boolean checked,Runnable action){
        return switchRow(body,icon,label,detail,checked,action);
    }
    Switch switchRow(LinearLayout target,WorkbenchIcon.Kind icon,String label,String detail,boolean checked,Runnable action){
        Context c=getContext();LinearLayout row=WorkbenchUi.row(c,icon,label,detail,false,false);Switch toggle=new Switch(c);toggle.setShowText(false);toggle.setContentDescription(label);toggle.setChecked(checked);
        WorkbenchUi.styleSwitch(toggle);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.leftMargin=dp(12);row.addView(toggle,lp);target.addView(row);
        row.setOnClickListener(v->{if(toggle.isEnabled())toggle.performClick();});
        if(action!=null)toggle.setOnClickListener(v->runAfterDismiss(action));
        return toggle;
    }
    interface LiveToggle { void onToggle(boolean checked,Switch toggle); }
    /** In-place switch: toggling keeps the menu open and only flips the switch state. */
    Switch switchRowLive(WorkbenchIcon.Kind icon,String label,String detail,boolean checked,LiveToggle action){
        Context c=getContext();LinearLayout row=WorkbenchUi.row(c,icon,label,detail,false,false);Switch toggle=new Switch(c);toggle.setShowText(false);toggle.setContentDescription(label);toggle.setChecked(checked);
        WorkbenchUi.styleSwitch(toggle);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);lp.leftMargin=dp(12);row.addView(toggle,lp);body.addView(row);
        row.setOnClickListener(v->{if(toggle.isEnabled())toggle.performClick();});
        if(action!=null)toggle.setOnClickListener(v->action.onToggle(toggle.isChecked(),toggle));
        return toggle;
    }
    void updateSubtitle(String subtitle){
        if(subtitleView==null)return;
        if(subtitle==null||subtitle.isEmpty()){subtitleView.setVisibility(View.GONE);return;}
        subtitleView.setVisibility(View.VISIBLE);subtitleView.setText(subtitle);
    }
    void divider(){View line=new View(getContext());line.setBackgroundColor(WorkbenchUi.LINE);LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(1));lp.setMargins(dp(12),dp(8),dp(12),dp(8));body.addView(line,lp);}
    /** Replace the default title/subtitle column with custom heading content (weight 1 slot). */
    void headingContent(View content){
        int index=heading.indexOfChild(words);
        heading.removeView(words);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);lp.setMarginStart(dp(6));
        heading.addView(content,index,lp);
    }
    /** Stage menus stay in the host window; text editors keep a separate IME-capable window. */
    void preferHostSurface(){if(overlay||activity==null)return;if(!hasEditor(panel))hostSurface=new HostModalSurface(activity,panel,this::dismiss,this::fit);}
    private static boolean hasEditor(View view){
        if(view instanceof EditText)return true;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++)if(hasEditor(group.getChildAt(i)))return true;}
        return false;
    }
    boolean inHost(){return hostSurface!=null;}
    @Override public boolean isShowing(){return inHost()?hostSurface.isShowing():super.isShowing();}
    @Override public void setOnDismissListener(android.content.DialogInterface.OnDismissListener listener){dismissed=listener;super.setOnDismissListener(listener);}
    @Override public void show(){if(inHost()){hostSurface.show();fit();}else{fitWindow();super.show();}}
    @Override public void dismiss(){
        if(!inHost()){super.dismiss();return;}
        if(!isShowing())return;hostSurface.dismiss();if(dismissed!=null)dismissed.onDismiss(this);
    }
    @Override public void onBackPressed(){if(inHost())dismiss();else super.onBackPressed();}
    void fit(){
        if(isShowing())fitWindow();
    }
    private void fitWindow(){
        Rect bounds;Insets safe;int keyboard=0;
        if(overlay){
            if(android.os.Build.VERSION.SDK_INT>=30){
                WindowManager wm=(WindowManager)getContext().getSystemService(Context.WINDOW_SERVICE);
                android.view.WindowMetrics metrics=wm.getCurrentWindowMetrics();
                bounds=new Rect(metrics.getBounds());
                WindowInsets wi=metrics.getWindowInsets();
                Insets si=wi.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                safe=Insets.of(si.left,si.top,si.right,si.bottom);
            }else{
                android.util.DisplayMetrics dm=getContext().getResources().getDisplayMetrics();
                bounds=new Rect(0,0,dm.widthPixels,dm.heightPixels);safe=Insets.NONE;
            }
        }else{
            bounds=WindowCompat.currentWindowBounds(activity);
            WindowInsets metricsInsets=WindowCompat.currentWindowInsets(activity,activity.getWindow().getDecorView());
            safe=WindowCompat.systemBarsAndCutoutInsets(metricsInsets);
            WindowInsets root=panel.getRootWindowInsets();keyboard=ignoreImeResize?0:WindowCompat.imeInsets(root).bottom;
        }
        if(inHost()){
            Rect usable=hostSurface.available(bounds,safe,keyboard);
            int hostW=Math.max(1,usable.width());
            int hostGap=Math.min(dp(32),hostW/4);
            int hostWidth=Math.min(dp(preferredWidth),Math.max(1,hostW-hostGap));
            hostWidth=Math.max(hostWidth,Math.min(dp(240),hostW));
            int hostMaxH=Math.max(1,usable.height()-Math.min(dp(32),usable.height()/4));
            panel.maxHeight=hostMaxH;
            panel.measure(View.MeasureSpec.makeMeasureSpec(hostWidth,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(panel.maxHeight,View.MeasureSpec.AT_MOST));
            hostSurface.place(hostWidth,panel.getMeasuredHeight(),usable,anchor,centerAnchor);return;
        }
        int boundsW=Math.max(1,bounds.width()-safe.left-safe.right);
        int gapW=Math.min(dp(32),boundsW/4);
        int available=Math.max(1,bounds.height()-safe.top-Math.max(safe.bottom,keyboard)-Math.min(dp(32),Math.max(1,bounds.height()-safe.top-Math.max(safe.bottom,keyboard))/4));
        int width=Math.min(dp(preferredWidth),Math.max(1,boundsW-gapW));
        width=Math.max(width,Math.min(dp(240),boundsW));
        boolean resized=panel.maxHeight!=available;panel.maxHeight=available;panel.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(available,View.MeasureSpec.AT_MOST));
        WindowManager.LayoutParams attrs=getWindow().getAttributes();int gravity=Gravity.CENTER,x=0,y=0;
        if(anchor!=null&&anchor.isAttachedToWindow()){
            int[] location=new int[2];anchor.getLocationOnScreen(location);gravity=Gravity.TOP|Gravity.LEFT;
            if(centerAnchor){
                int cx=location[0]+anchor.getWidth()/2-bounds.left-safe.left;
                int cy=location[1]+anchor.getHeight()/2-bounds.top-safe.top;
                x=Math.max(dp(16),Math.min(cx-width/2,bounds.width()-safe.left-safe.right-width-dp(16)));
                y=Math.max(dp(16),Math.min(cy-panel.getMeasuredHeight()/2,bounds.height()-safe.top-safe.bottom-panel.getMeasuredHeight()-dp(16)));
            }else{
                x=Math.max(dp(16),Math.min(location[0]-bounds.left-safe.left,bounds.width()-safe.left-safe.right-width-dp(16)));
                y=Math.max(dp(16),Math.min(location[1]+anchor.getHeight()+dp(8)-bounds.top-safe.top,bounds.height()-safe.top-safe.bottom-panel.getMeasuredHeight()-dp(16)));
            }
        }
        if(attrs.width!=width||attrs.height!=WindowManager.LayoutParams.WRAP_CONTENT||attrs.gravity!=gravity||attrs.x!=x||attrs.y!=y){attrs.width=width;attrs.height=WindowManager.LayoutParams.WRAP_CONTENT;attrs.gravity=gravity;attrs.x=x;attrs.y=y;getWindow().setAttributes(attrs);}
        if(resized)panel.requestLayout();
    }
    private int dp(float value){return WorkbenchUi.dp(getContext(),value);}
    private static final class Panel extends LinearLayout {
        int maxHeight=Integer.MAX_VALUE;
        Panel(Context c){super(c);}
        @Override protected void onMeasure(int width,int height){int limit=Math.min(maxHeight,View.MeasureSpec.getSize(height));super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(limit,View.MeasureSpec.AT_MOST));}
    }
}
