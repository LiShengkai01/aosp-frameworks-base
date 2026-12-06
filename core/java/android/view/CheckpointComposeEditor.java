package android.view;

import android.graphics.Rect;
import android.os.SystemClock;
import android.view.inputmethod.InputMethodManager;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.json.JSONObject;

/** A bounded public field of the one Compose host serving the keyboard. No semantic callback is invoked. */
final class CheckpointComposeEditor {
    static final String HOST = "androidx.compose.ui.platform.AndroidComposeView";
    private static final String SEM = "androidx.compose.ui.semantics.";
    private final long limit;
    private final Method config, children, parent, read, hidden, bounds;
    private final Field id, packedRange;
    private final Field[] edges;
    private final Class<?> annotated, rangeClass;
    private final Object password, sensitive, tag, focused, editable, input, selection, disabled, setText, setSelection;
    private final HashSet<Integer> visited=new HashSet<>();
    private final HashMap<String,Integer> tags=new HashMap<>();
    private Object focusedNode, focusedConfig;
    private String focusedTag;

    private static Object key(Class<?> owner,String name) throws ReflectiveOperationException {
        return owner.getField(name).get(null);
    }
    private CheckpointComposeEditor(ClassLoader loader,long limit) throws ReflectiveOperationException {
        this.limit=limit;
        Class<?> node=loader.loadClass(SEM+"SemanticsNode");
        Class<?> cfg=loader.loadClass(SEM+"SemanticsConfiguration");
        Class<?> k=loader.loadClass(SEM+"SemanticsPropertyKey");
        Class<?> props=loader.loadClass(SEM+"SemanticsProperties");
        Class<?> acts=loader.loadClass(SEM+"SemanticsActions");
        Class<?> rect=loader.loadClass("androidx.compose.ui.geometry.Rect");
        annotated=loader.loadClass("androidx.compose.ui.text.AnnotatedString");
        rangeClass=loader.loadClass("androidx.compose.ui.text.TextRange");
        packedRange=rangeClass.getField("packedValue");
        config=node.getMethod("getConfig");
        children=node.getMethod("getChildren$ui",boolean.class,boolean.class);
        parent=node.getMethod("getParent");id=node.getField("id");
        hidden=loader.loadClass(SEM+"SemanticsOwnerKt").getMethod("isHidden",node);
        read=loader.loadClass(SEM+"SemanticsConfigurationKt").getMethod("getOrNull",cfg,k);
        bounds=node.getMethod("getBoundsInWindow");
        edges=new Field[]{rect.getField("left"),rect.getField("top"),rect.getField("right"),rect.getField("bottom")};
        password=key(props,"Password");sensitive=key(props,"IsSensitiveData");disabled=key(props,"Disabled");
        tag=key(props,"TestTag");focused=key(props,"Focused");editable=key(props,"EditableText");
        input=key(props,"InputText");selection=key(props,"TextSelectionRange");
        setText=key(acts,"SetText");setSelection=key(acts,"SetSelection");
    }
    private Object value(Object cfg,Object k) throws ReflectiveOperationException {
        return read.invoke(null,cfg,k);
    }
    private void visit(Object node,Integer parentId,int depth) throws Exception {
        if (SystemClock.uptimeMillis()>=limit) throw new IllegalStateException("TIME_BUDGET");
        if (depth>24 || visited.size()>=64) throw new IllegalStateException("NODE_BUDGET");
        int current=id.getInt(node);
        if (!visited.add(current)) throw new IllegalStateException("DUPLICATE_NODE");
        if (parentId!=null) {
            Object p=parent.invoke(node);
            if (p==null || id.getInt(p)!=parentId) throw new IllegalStateException("PARENT_CHANGED");
        }
        Object cfg=config.invoke(node);
        Object marked=value(cfg,sensitive);
        if (Boolean.TRUE.equals(hidden.invoke(null,node)) || value(cfg,password)!=null
                || marked!=null && !Boolean.FALSE.equals(marked)) throw new IllegalStateException("UNVERIFIED_BRANCH");
        Object t=value(cfg,tag);
        String stableTag=t instanceof String && !((String)t).isEmpty() && ((String)t).length()<=96 ? (String)t : null;
        if (stableTag!=null) tags.put(stableTag,tags.getOrDefault(stableTag,0)+1);
        if (Boolean.TRUE.equals(value(cfg,focused))) {
            if (focusedNode!=null) throw new IllegalStateException("AMBIGUOUS_FOCUS");
            focusedNode=node;focusedConfig=cfg;focusedTag=stableTag;
        }
        Object items=children.invoke(node,false,false);
        if (!(items instanceof List) || ((List<?>)items).size()>64-visited.size()) throw new IllegalStateException("NODE_BUDGET");
        for (Object child:(List<?>)items) visit(child,current,depth+1);
    }
    private static String digest(String tag) throws Exception {
        byte[] bytes=MessageDigest.getInstance("SHA-256").digest(tag.getBytes(StandardCharsets.UTF_8));
        String digits="0123456789abcdef";char[] chars=new char[2*bytes.length];
        for (int i=0;i<bytes.length;i++) {
            chars[2*i]=digits.charAt((bytes[i]&255)>>>4);chars[2*i+1]=digits.charAt(bytes[i]&15);
        }
        return new String(chars);
    }
    private JSONObject editor(View host) throws Exception {
        if (focusedNode==null || focusedTag==null || !focusedTag.matches("[A-Za-z0-9_.:/-]{1,96}")
                || tags.getOrDefault(focusedTag,0)!=1) throw new IllegalStateException("NO_UNIQUE_FOCUSED_TAG");
        if (value(focusedConfig,disabled)!=null || value(focusedConfig,setText)==null || value(focusedConfig,setSelection)==null)
            throw new IllegalStateException("EDITOR_ACTIONS_UNAVAILABLE");
        Object shown=value(focusedConfig,editable);
        Object raw=value(focusedConfig,input);
        Object range=value(focusedConfig,selection);
        if (shown==null || shown.getClass()!=annotated || !(shown instanceof CharSequence)) throw new IllegalStateException("VISIBLE_TEXT_UNAVAILABLE");
        if (raw==null || raw.getClass()!=annotated || !(raw instanceof CharSequence)) throw new IllegalStateException("INPUT_TEXT_UNAVAILABLE");
        if (range==null || range.getClass()!=rangeClass) throw new IllegalStateException("SELECTION_UNAVAILABLE");
        CharSequence display=(CharSequence)shown,source=(CharSequence)raw;
        int len=display.length();
        if (len>256 || source.length()!=len) throw new IllegalStateException("TRANSFORMED_OR_LONG");
        char[] copy=new char[len];
        for (int i=0;i<len;i++) {
            char ch=display.charAt(i);
            if (Character.isISOControl(ch) || ch==0x2028 || ch==0x2029 || ch!=source.charAt(i)) throw new IllegalStateException("TRANSFORMED_OR_LONG");
            copy[i]=ch;
        }
        long offset=packedRange.getLong(range);
        int start=(int)(offset>>>32),end=(int)offset;
        if (start<0 || end<0 || start>len || end>len) throw new IllegalStateException("SELECTION_UNAVAILABLE");
        Object r=bounds.invoke(focusedNode);float[] xy=new float[4];
        for (int i=0;i<4;i++) {xy[i]=edges[i].getFloat(r);if (!Float.isFinite(xy[i])) throw new IllegalStateException("BOUNDS_UNAVAILABLE");}
        Rect clipped=new Rect();int[] location=new int[2];host.getLocationInWindow(location);
        if (!host.getLocalVisibleRect(clipped)) throw new IllegalStateException("BOUNDS_UNAVAILABLE");
        clipped.offset(location[0],location[1]);
        Rect field=new Rect((int)Math.floor(xy[0]),(int)Math.floor(xy[1]),(int)Math.ceil(xy[2]),(int)Math.ceil(xy[3]));
        if (!clipped.contains(field) || field.isEmpty()) throw new IllegalStateException("BOUNDS_UNAVAILABLE");
        return new JSONObject().put("status","VERIFIED").put("key",digest(focusedTag)).put("node",id.getInt(focusedNode))
                .put("text",new String(copy)).put("start",start).put("end",end).put("visited",visited.size());
    }
    static JSONObject read(View host,long deadline) throws org.json.JSONException {
        JSONObject no=new JSONObject();
        try {
            InputMethodManager ime=host.getContext().getSystemService(InputMethodManager.class);
            if (!host.isFocused() || !host.hasWindowFocus() || !host.isShown() || !host.isEnabled()
                    || host.isContentSensitive() || host.isCredential() || ime==null || !ime.hasCheckpointPublicTextConnection(host))
                return no.put("status","NO_PUBLIC_TEXT_CONNECTION");
            long limit=Math.min(deadline,SystemClock.uptimeMillis()+35);
            Method ownerGetter=host.getClass().getMethod("getSemanticsOwner");
            if (!ownerGetter.getReturnType().getName().equals(SEM+"SemanticsOwner")) return no.put("status","OWNER_UNAVAILABLE");
            Object owner=ownerGetter.invoke(host);
            Method rootGetter=ownerGetter.getReturnType().getMethod("getUnmergedRootSemanticsNode");
            Object root=rootGetter.invoke(owner);
            CheckpointComposeEditor probe=new CheckpointComposeEditor(host.getClass().getClassLoader(),limit);
            probe.visit(root,null,0);
            JSONObject editor=probe.editor(host);
            if (SystemClock.uptimeMillis()>=limit || ownerGetter.invoke(host)!=owner || probe.id.getInt(root)!=probe.id.getInt(rootGetter.invoke(owner))
                    || !host.hasWindowFocus() || !host.isFocused() || !ime.hasCheckpointPublicTextConnection(host))
                return no.put("status","EDITOR_CHANGED");
            return editor;
        } catch (IllegalStateException unavailable) {
            return no.put("status",unavailable.getMessage());
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return no.put("status","ABI_UNAVAILABLE");
        } catch (Exception unavailable) {
            return no.put("status","READ_UNAVAILABLE");
        }
    }
}
