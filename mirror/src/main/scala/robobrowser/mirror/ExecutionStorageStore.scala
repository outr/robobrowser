package robobrowser.mirror

import fabric.*
import fabric.io.{JsonFormatter,JsonParser}
import fabric.rw.*
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as NioFiles,LinkOption,Path,StandardCopyOption,StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions

/** Where a profile's storage checkpoints are kept (2.5.9): one file per origin and a small index, so a save writes only its own origin's file and the
  * index, never the whole profile (which held every origin's copy, up to 512 MiB, and was rewritten whole on each save before). */
private[mirror] trait ExecutionStorageStore {
  /** What the profile holds: each origin's revision, size (its file's bytes) and when it was last saved or read. */
  def index:Map[String,ExecutionStorageStore.Entry]
  /** An origin's saved copy, if it has one. */
  def load(origin:String):Option[Json]
  /** `origin`'s copy written, then the index naming `entries` (the dropped origins no longer in it), then the dropped origins' copies deleted. Nothing is
    * acknowledged unless this returns: a failure leaves the index as it was. */
  def save(origin:String,record:Json,entries:Map[String,ExecutionStorageStore.Entry],dropped:Iterable[String]):Unit
}

private[mirror] object ExecutionStorageStore {
  final case class Entry(revision:Long,size:Long,used:Long) derives RW
  private final case class Index(version:Int,origins:Map[String,Entry]) derives RW
  def bytesOf(j:Json):Array[Byte]=JsonFormatter.Compact(j).getBytes(UTF_8)

  /** In memory only (a session with no profile), or `persist`ed whole as one value (specs). */
  final class Memory(initial:Json=obj(),persist:Json=>Unit=_=>()) extends ExecutionStorageStore {
    private var records=initial.asObj.value.toMap
    private var entries=records.map((o,r)=>o->Entry(r.get("revision").map(_.asLong).getOrElse(0L),bytesOf(r).length.toLong,r.get("used").map(_.asLong).getOrElse(0L)))
    def index:Map[String,Entry]=synchronized(entries)
    def load(origin:String):Option[Json]=synchronized(records.get(origin))
    def save(origin:String,record:Json,next:Map[String,Entry],dropped:Iterable[String]):Unit=synchronized {
      val updated=(records--dropped).updated(origin,record)
      persist(obj(updated.toList*))
      records=updated;entries=next
    }
  }

  /** A directory of its own beside the profile (`<profile>.storage/`, 0700): `index.json` and `<sha-256 of the origin>.json` per origin (0600), each
    * written to a temporary file, forced and moved into place. A profile from before (every origin's copy in its `storage` field, `legacy`) is moved
    * here once, as the directory is first made; its index is what says it was. Copies no index names (a save cut short before its index) are removed. */
  final class Files(directory:Path,legacy:Option[Json]) extends ExecutionStorageStore {
    private val dir=directory.toAbsolutePath.normalize()
    private val indexPath=dir.resolve("index.json")
    private val owner=PosixFilePermissions.fromString("rw-------")
    NioFiles.createDirectories(dir)
    require(!NioFiles.isSymbolicLink(dir),"Storage directory cannot be a symlink")
    NioFiles.setPosixFilePermissions(dir,PosixFilePermissions.fromString("rwx------"))
    private var entries:Map[String,Entry]=
      if(NioFiles.exists(indexPath,LinkOption.NOFOLLOW_LINKS)){
        require(!NioFiles.isSymbolicLink(indexPath)&&NioFiles.size(indexPath)<=16L*1024*1024,"Invalid storage index")
        JsonParser(NioFiles.readString(indexPath)).as[Index].origins
      }else {
        // moved once from the single-file profile: each origin's copy, then the index that says it is done
        val moved=legacy.map(_.asObj.value.toMap).getOrElse(Map.empty).map { (origin,record)=>
          val bytes=bytesOf(record);write(fileOf(origin),bytes)
          origin->Entry(record.get("revision").map(_.asLong).getOrElse(0L),bytes.length.toLong,record.get("used").map(_.asLong).getOrElse(0L))
        }
        write(indexPath,bytesOf(Index(1,moved).json))
        moved
      }
    // what a save cut short left: a copy no index names, a temporary file
    locally {
      val named=entries.keySet.map(fileName)+"index.json"
      val listing=NioFiles.list(dir)
      try listing.toArray.toList.map(_.asInstanceOf[Path]).filter(p => !named(p.getFileName.toString)).foreach(NioFiles.deleteIfExists(_))
      finally listing.close()
    }
    private def fileName(origin:String):String=
      java.security.MessageDigest.getInstance("SHA-256").digest(origin.getBytes(UTF_8)).map(b=>f"${b&0xff}%02x").mkString+".json"
    private def fileOf(origin:String):Path=dir.resolve(fileName(origin))
    private def write(path:Path,bytes:Array[Byte]):Unit={
      val temp=NioFiles.createTempFile(dir,"save-",".tmp",PosixFilePermissions.asFileAttribute(owner))
      try {
        val output=FileChannel.open(temp,StandardOpenOption.WRITE)
        try {val buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining)output.write(buffer);output.force(true)}finally output.close()
        NioFiles.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
      }finally NioFiles.deleteIfExists(temp)
    }
    def index:Map[String,Entry]=synchronized(entries)
    def load(origin:String):Option[Json]=synchronized {
      if(!entries.contains(origin))None
      else {
        val path=fileOf(origin)
        if(!NioFiles.exists(path,LinkOption.NOFOLLOW_LINKS))None
        else {
          require(!NioFiles.isSymbolicLink(path)&&NioFiles.size(path)<=ExecutionStorage.OriginLimit+1024*1024,"Invalid storage file")
          Some(JsonParser(NioFiles.readString(path)))
        }
      }
    }
    def save(origin:String,record:Json,next:Map[String,Entry],dropped:Iterable[String]):Unit=synchronized {
      write(fileOf(origin),bytesOf(record))
      write(indexPath,bytesOf(Index(1,next).json))
      entries=next
      dropped.foreach(o=>NioFiles.deleteIfExists(fileOf(o)))
    }
  }
}
