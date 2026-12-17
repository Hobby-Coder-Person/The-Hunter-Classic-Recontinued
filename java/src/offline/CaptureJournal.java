package offline;

import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/**
 * Lossless, serialized local request/response journal.
 *
 * Contains private profile data and, from schema 3, the request headers - so
 * it also holds session ids and bearer tokens verbatim. That is deliberate: a
 * capture that drops the authentication is not replayable. Treat the file as
 * credential material and never publish one.
 *
 * Schema 3 adds requestHeaders, responseHeaders and the peer/PID fields that
 * say which window a request came from. Schema 2 lines stay readable: the new
 * keys are absent rather than empty on older records.
 */
final class CaptureJournal {
    private CaptureJournal() { }

    static void append(File file, String method, String host, String uri,
            String session, byte[] request, int status, String contentType, byte[] response, String source) throws IOException {
        append(file, method, host, uri, session, request, status, contentType, response, source, null, null, null, null, null);
    }

    static synchronized void append(File file, String method, String host, String uri,
            String session, byte[] request, int status, String contentType, byte[] response, String source,
            Map<String,List<String>> requestHeaders, Map<String,List<String>> responseHeaders,
            String peer, Integer clientPid, String clientProcess) throws IOException {
        Map<String,Object> entry=new LinkedHashMap<String,Object>();
        entry.put("schemaVersion",3L);entry.put("t",java.time.Instant.now().toString());
        entry.put("source",source);entry.put("method",method);entry.put("host",host);entry.put("path",uri);
        entry.put("session",session);entry.put("bytes",request.length);
        entry.put("bodyBase64",Base64.getEncoder().encodeToString(request));
        try {entry.put("body",StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(request)).toString());}
        catch(CharacterCodingException binary){entry.put("body",null);}
        entry.put("responseStatus",status);entry.put("responseContentType",contentType);
        entry.put("responseBase64",Base64.getEncoder().encodeToString(response));
        entry.put("requestHeaders",headers(requestHeaders));
        entry.put("responseHeaders",headers(responseHeaders));
        entry.put("peer",peer);entry.put("clientPid",clientPid==null?null:Long.valueOf(clientPid.longValue()));
        entry.put("clientProcess",clientProcess);
        Files.write(file.toPath(),(Json.write(entry,0)+"\n").getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }

    /**
     * Copy a header map into plain JSON types, sorted and case-insensitive so
     * two captures of the same request compare equal. Header names arrive from
     * the network, so anything that is not a token is dropped rather than
     * written into the journal as a key.
     */
    static Map<String,Object> headers(Map<String,List<String>> source) {
        if (source == null) return null;
        Map<String,Object> result=new TreeMap<String,Object>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String,List<String>> e : source.entrySet()) {
            if (e.getKey()==null || !e.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || e.getValue()==null) continue;
            List<Object> values=new ArrayList<Object>();
            for (String v : e.getValue()) values.add(v);
            result.put(e.getKey(),values);
        }
        return result;
    }
}
