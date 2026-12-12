import java.io.*;
import java.security.SecureRandom;
import org.json.JSONObject;
import wtf.mahdi.glassesconnect.soul.pc.PeerWire;

class PeerSmoke {
    public static void main(String[] args) throws Exception {
        JSONObject qr = new JSONObject(new BufferedReader(new InputStreamReader(System.in,"UTF-8")).readLine());
        byte[] key=new byte[32];
        new SecureRandom().nextBytes(key);
        PeerWire peer=new PeerWire(qr.getString("mode"), qr.getString("ticket"),key);
        try {
            JSONObject paired=peer.exchange("/pair",qr);
            if (paired.getInt("code")!=200) throw new AssertionError("pair");
            JSONObject caps=peer.exchange("/v1/plugin/capabilities",new JSONObject());
            if (caps.getJSONObject("data").getJSONArray("tools").length()!=4) throw new AssertionError("caps");
            JSONObject chunk=peer.exchange("/download",new JSONObject().put("path","demo/sample.txt").put("offset",1));
            if (!chunk.getJSONObject("data").optString("chunk").equals("YmM=")) throw new AssertionError(chunk);
            System.out.println("OK "+peer.getRoute());
        } finally { peer.stop(); }
    }
}
