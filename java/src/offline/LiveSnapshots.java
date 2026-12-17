package offline;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Preserve complete official connect payloads separately from the player's offline profile. */
final class LiveSnapshots {
    private LiveSnapshots() { }
    static synchronized String capture(File data,byte[] response)throws IOException {
        Object value;
        try{value=Json.parse(new String(response,StandardCharsets.UTF_8));}catch(RuntimeException invalid){return "Connect reply is not a plain JSON snapshot; raw bytes retained in journal.";}
        if(!(value instanceof Map))return "Connect reply is not a snapshot object; raw bytes retained in journal.";
        Map<String,Object> root=Mods.object(value);
        if(!(root.get("inventory") instanceof Map)||!(root.get("populations") instanceof List)||!(root.get("expedition") instanceof Map)
                ||!(root.get("locations") instanceof List || root.get("locations") instanceof Map)
                ||!(root.get("spawn") instanceof List || root.get("spawn") instanceof Map))
            return "Connect reply lacks complete reserve/profile blocks; raw bytes retained in journal.";
        int reserve=Harvest.reserveOf(root);
        if(reserve<0)return "Unknown reserve in connect response; raw bytes retained in journal.";
        File file=new File(data,"capture/live-profiles/"+Preservation.sha256(response)+".json");
        if(!file.exists())Preservation.atomic(file,response);
        return "LIVE snapshot archived; "+Harvest.captureSnapshot(file,data);
    }
}
