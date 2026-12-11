package com.x320.coverscreen;
import android.os.Bundle;
import android.content.SharedPreferences;
import android.content.ContentResolver;
import android.provider.Settings;
import java.util.*;
final class OrbitSettings {
 static final String ACTION="com.x320.coverscreen.CONFIGURE_V1", PERMISSION="com.x320.coverscreen.permission.CONFIGURE_ORBIT", TIMEOUT="x320_cover_exterior_timeout_ms", AWAKE="x320_cover_music_awake";
 static final String UNLOCK_METHOD="external_keyguard_setting", ONE_KEY="ekeyguard_one_key", TWO_KEYS="ekeyguard_two_keys", NATIVE_OFF="ekeyguard_off";
 static final String[] GROUPS={"Appearance","Clock & widgets","Notifications","Security & privacy","Display","Menu customization"};
 static final String[] MENU={"Notifications","Music","Controls","Recent calls","Settings","Contacts"};
 static class Option {final int group;final String key,label;final Object def;final Object[] values;final String[] labels;Option(int g,String k,String l,Object d,Object[] v,String[] n){group=g;key=k;label=l;def=d;values=v;labels=n;}String text(Object v){if(values!=null)for(int i=0;i<values.length;i++)if(values[i].equals(v))return labels[i];return String.valueOf(v);}}
 static final Map<String,Option> OPTIONS=new LinkedHashMap<>();
 static void add(int g,String k,String l,Object d,Object[] v,String... n){OPTIONS.put(k,new Option(g,k,l,d,v,n));}
 static void b(int g,String k,String l,boolean d,String off,String on){add(g,k,l,d,new Object[]{false,true},off,on);}
 static void i(int g,String k,String l,int d,String... n){Object[] v=new Object[n.length];for(int x=0;x<v.length;x++)v[x]=x;add(g,k,l,d,v,n);}
 static {b(0,"horizon_ui","Interface style",true,"Classic","Eclipse");i(0,"accent_index","Accent color",0,"Emerald","Ocean","Crimson","Amber","Violet","Rose","Cyan","White");b(0,"light_theme","Theme",false,"Dark","Light");b(0,"hud_accent","Status bar color",false,"Theme","Accent");b(0,"softkey_accent","Button label color",false,"Theme","Accent");b(0,"grid_menu","Menu layout",false,"List","Grid");
 i(1,"clock_face","Clock face",0,"Classic Analog","Modern Analog","Minimal Analog","Digital","Retro Digital","Hybrid");b(1,"clock_accent","Clock color",false,"Theme","Accent");b(1,"seconds_accent","Seconds color",false,"Theme","Accent");b(1,"clock_hide_seconds","Show seconds",false,"On","Off");b(1,"clock_24hour","Time format",true,"12h","24h");b(1,"clock_hide_date","Show date",false,"On","Off");i(1,"clock_widget","Home widget",0,"None","Music","Notifications","Weather");b(1,"widget_auto_hide","Auto-hide widget",true,"Off","On");add(1,"weather_zip","US ZIP code","",null);b(1,"weather_f","Temperature units",true,"Celsius","Fahrenheit");b(1,"music_lock_screen","Music lock screen",false,"Off","On");
 b(2,"notification_popups","Show popups",true,"Off","On");add(2,"notification_duration","Popup duration",5,new Object[]{3,5,10,15},"3 sec","5 sec","10 sec","15 sec");b(2,"notification_wake","Wake display",true,"Off","On");b(2,"notification_icons","Show app icons",true,"Off","On");b(2,"notification_count","Show count",true,"Off","On");i(2,"notification_privacy","Notification privacy",1,"Hidden","App only","Details");b(2,"notification_progress","Popup timer",true,"Off","On");
 b(3,"hide_call_identity","Caller ID",false,"Shown","Hidden");b(3,"restrict_quick_settings","Lock controls",false,"Off","On");b(3,"music_lock_deferred","Keep music unlocked",true,"Off","On");
 add(4,TIMEOUT,"Screen timeout",0,new Object[]{0,5000,10000,15000,20000,30000,60000,120000},"Native","5 sec","10 sec","15 sec","20 sec","30 sec","60 sec","120 sec");add(4,"display_dimming","Software brightness",100,new Object[]{25,50,75,100},"25%","50%","75%","100%");add(4,AWAKE,"Keep music screen on",0,new Object[]{0,1},"Off","On");add(5,"menu_order","Menu order","2,3,4,5,7,6",null);add(5,"menu_hidden","Hidden items",0,null);}
 static boolean global(String k){return TIMEOUT.equals(k)||AWAKE.equals(k);}
 static boolean valid(Option o,Object v){if(o==null||v==null||!o.def.getClass().equals(v.getClass()))return false;if(o.values!=null){for(Object a:o.values)if(a.equals(v))return true;return false;}if(o.key.equals("weather_zip"))return ((String)v).matches("[0-9]{5}|^$");if(o.key.equals("menu_hidden"))return (((Integer)v)&~(4|8|16|32|128))==0;if(o.key.equals("menu_order")){String[] a=((String)v).split(",",-1);if(a.length!=6)return false;int seen=0;for(String x:a){if(!x.matches("[2-7]"))return false;int bit=1<<Integer.parseInt(x);if((seen&bit)!=0)return false;seen|=bit;}return true;}return false;}
 static void validate(Bundle b){for(String k:b.keySet())if(!valid(OPTIONS.get(k),b.get(k)))throw new IllegalArgumentException("Invalid setting");}
 static void put(Bundle b,String k,Object v){if(v instanceof Boolean)b.putBoolean(k,(Boolean)v);else if(v instanceof Integer)b.putInt(k,(Integer)v);else b.putString(k,(String)v);}
 static Bundle defaults(){Bundle b=new Bundle();for(Option o:OPTIONS.values())put(b,o.key,o.def);return b;}
 static Bundle snapshot(SharedPreferences p,ContentResolver r){Bundle b=new Bundle();Map<String,?> m=p.getAll();for(Option o:OPTIONS.values()){Object v=global(o.key)?Settings.Global.getInt(r,o.key,(Integer)o.def):m.get(o.key);put(b,o.key,valid(o,v)?v:o.def);}return b;}
}
