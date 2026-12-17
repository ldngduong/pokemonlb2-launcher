package me.magnum.melonds.legend
import java.io.*
import java.net.*
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

fun main(args:Array<String>) {
    val (base,target,folder) = args.map { File(it) }
    val stop = AtomicBoolean()
    val meta = File(folder,RomDelta.META)
    val m = JSONObject(meta.readText())
    val files = listOf(meta,File(folder,RomDelta.PATCH),target).associateBy { it.name }
    val list = files.map { (name,f) -> JSONObject().put("name",name)
        .put("browser_download_url","https://github.com/"+name).put("size",f.length())
        .put("digest","sha256:"+RomDelta.digest(f,stop)) }
    val json = JSONObject().put("assets",list + JSONObject().put("name","PokemonLegendBlack2-DraSticAdapter.lba"))
        .put("tag_name","v"+m.getString("to").removePrefix("Beta ")).toString()
    val hits = mutableListOf<String>()
    URL.setURLStreamHandlerFactory { object: URLStreamHandler() {
        override fun openConnection(u: URL) = object: HttpURLConnection(u) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy() = false
            override fun getResponseCode() = 200
            override fun getInputStream(): InputStream {
                if (u.host=="api.github.com") return json.byteInputStream()
                val name=u.path.substringAfterLast('/')
                hits.add(name)
                return files.getValue(name).inputStream()
            }
        }
    }}
    val dest = File.createTempFile("android", ".part",folder)
    try {
        val old = legacy.ReleaseClient.fetchLatestRelease()
        legacy.ReleaseClient.downloadFile(old.downloadUrl, dest,old.fileSize,stop) { _,_,_,_-> }
        check(hits == listOf(target.name) && RomDelta.digest(dest,stop)==m.getString("targetSha256"))
        println("Android 1.0.9 PASS "+hits)
        dest.delete()
        hits.clear()
        val current = ReleaseClient.fetchLatestRelease()
        RomDelta.prepare(current, base, m.getString("from"),dest,stop,{}) { url,file,bytes ->
            ReleaseClient.downloadFile(url,file,bytes,stop) { _,_,_,_-> }
        }
        check(hits==listOf(meta.name,RomDelta.PATCH) && RomDelta.digest(dest,stop)==m.getString("targetSha256"))
        println("Android 1.0.10 PASS "+hits)
    } finally { dest.delete() }
}
