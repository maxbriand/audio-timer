package com.maxbriand.audiotimer;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.ArrayList;

/*
 * The page's handle on the daily anxiety check (⚙ → Day): the switch and the hour in one
 * call, pushed on every launch like the other alarms so the two sides cannot drift, and
 * answered with what got armed. test() rings it through the real path. askAccess() asks for
 * the calendar and the call log when the switch is turned on, rather than at the first
 * midnight ring.
 */
@CapacitorPlugin(name = "AnxietyCheck")
public class AnxietyCheckPlugin extends Plugin {

  @PluginMethod
  public void configure(PluginCall call){
    AnxietyCheck.configure(getContext(), Boolean.TRUE.equals(call.getBoolean("on", false)),
      call.getString("time", AnxietyCheck.TIME_DEFAULT));
    status(call);
  }

  @PluginMethod
  public void status(PluginCall call){
    Context c = getContext();
    JSObject r = new JSObject();
    r.put("on", AnxietyCheck.on(c));
    r.put("time", AnxietyCheck.time(c));
    r.put("nextAt", String.valueOf(AnxietyCheck.nextAt(c)));     // epoch ms travel as strings
    r.put("calendar", allowed(Manifest.permission.READ_CALENDAR));
    r.put("callLog", allowed(Manifest.permission.READ_CALL_LOG));
    r.put("last", AnxietyCheck.last(c));
    call.resolve(r);
  }

  private boolean allowed(String perm){
    return getContext().checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
  }

  @PluginMethod
  public void askAccess(PluginCall call){
    ArrayList<String> need = new ArrayList<>();
    if (!allowed(Manifest.permission.READ_CALENDAR)) need.add(Manifest.permission.READ_CALENDAR);
    if (!allowed(Manifest.permission.READ_CALL_LOG)) need.add(Manifest.permission.READ_CALL_LOG);
    if (!need.isEmpty()) getActivity().requestPermissions(need.toArray(new String[0]), 12);
    call.resolve();
  }

  @PluginMethod
  public void test(PluginCall call){
    AnxietyCheck.ringTest(getContext());      // through the real ring, not straight to the screen
    call.resolve();
  }
}
