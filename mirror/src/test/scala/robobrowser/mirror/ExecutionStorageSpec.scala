package robobrowser.mirror

import fabric.*
import org.scalatest.funsuite.AnyFunSuite

class ExecutionStorageSpec extends AnyFunSuite {
  private def write(revision:Long,value:String)=obj("revision"->num(revision),"namespace"->str("main"),"local"->obj("key"->str(value)),"session"->obj(),"databases"->arr())
  test("checkpoints isolate origins and reject stale writers without replacing data") {
    var disk:Json=obj();val s=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),v=>disk=v))
    assert(s.write("https://a",write(0,"one"))("revision").asLong==1)
    assert(s.read("https://b")("local")==obj())
    assert(s.write("https://a",write(0,"one"))("revision").asLong==1)
    // a stale writer is told the current revision (the page rebases its pending data over it), never a bare refusal
    assert(intercept[ExecutionStorageConflict]{s.write("https://a",write(0,"stale"))}.revision==1)
    assert(s.write("https://a",write(1,"rebased"))("revision").asLong==2)
    assert(new ExecutionStorage(new ExecutionStorageStore.Memory(disk)) .read("https://a")("local")("key")==str("rebased"))
  }
  test("failed persistence never acknowledges or replaces the previous checkpoint") {
    val s=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),_=>throw new java.io.IOException("fixture")))
    intercept[java.io.IOException]{s.write("https://a",write(0,"one"))}
    assert(s.read("https://a")("revision").asLong==0)
  }
  test("storage requests enforce string values and namespaces") {
    val s=new ExecutionStorage(new ExecutionStorageStore.Memory())
    intercept[IllegalArgumentException]{s.write("https://a",obj("revision"->num(0),"namespace"->str("../invalid")))}
  }
  private def sized(revision:Long,chars:Int)=obj("revision"->num(revision),"namespace"->str("main"),"local"->obj("blob"->str("x"*chars)),"session"->obj(),"databases"->arr())
  test("many origins together past 12 MiB are each saved: the limit is per origin, not the profile's") {
    var disk:Json=obj();val s=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),v=>disk=v))
    // 20 sites of 1 MiB each: 20 MiB in all, which every save of the profile once refused
    for(i<-1 to 20)assert(s.write(s"https://site$i.example",sized(0,1024*1024))("revision").asLong==1)
    assert(s.held.size==20)
    val reopened=new ExecutionStorage(new ExecutionStorageStore.Memory(disk))
    assert((1 to 20).forall(i=>reopened.read(s"https://site$i.example")("local")("blob").asString.length==1024*1024))
    // one origin past its own 12 MiB is refused alone, saying so (the gateway answers it 413); the others stay
    val big=intercept[IllegalArgumentException]{s.write("https://huge.example",sized(0,13*1024*1024))}
    assert(big.getMessage.contains("exceeds 12 MiB"))
    assert(s.held.size==20&&s.read("https://huge.example")("revision").asLong==0)
  }
  test("past the profile's ceiling the least recently used origins' copies are dropped, never the one being written") {
    var now=0L;var disk:Json=obj()
    val one=ExecutionStorage.sizeOf(obj("local"->obj("blob"->str("x"*1000)),"databases"->arr(),"sessions"->obj("main"->obj()),"revision"->num(1),"used"->num(1)))
    // room for four origins' copies
    val s=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),v=>disk=v),originLimit=10000,profileLimit=one*4+10,clock=()=>{now+=1;now})
    for(i<-1 to 4)s.write(s"https://o$i",sized(0,1000))
    s.read("https://o1") // o1 used again: o2 is now the least recently used
    s.write("https://o5",sized(0,1000))
    assert(s.held==Set("https://o1","https://o3","https://o4","https://o5"))
    assert(!disk.asObj.value.contains("https://o2"))
    // a dropped origin starts again from 0: its page's stale save is answered with revision 0 and its rebased one is kept (dropping the next)
    assert(intercept[ExecutionStorageConflict]{s.write("https://o2",sized(1,1000))}.revision==0)
    assert(s.write("https://o2",sized(0,1000))("revision").asLong==1)
    assert(s.held==Set("https://o1","https://o4","https://o5","https://o2"))
    // an origin bigger than everything else together still saves, dropping all the others rather than refusing
    val t=new ExecutionStorage(new ExecutionStorageStore.Memory(),originLimit=10000,profileLimit=one*2+10,clock=()=>{now+=1;now})
    t.write("https://a",sized(0,1000));t.write("https://b",sized(0,1000))
    t.write("https://c",sized(0,2000))
    assert(t.held==Set("https://c"))
  }
  private def tempDir()=java.nio.file.Files.createTempDirectory("rb-storage-files-")
  private def remove(dir:java.nio.file.Path):Unit={val w=java.nio.file.Files.walk(dir);try w.sorted(java.util.Comparator.reverseOrder()).forEach(java.nio.file.Files.deleteIfExists(_))finally w.close()}
  private def listing(dir:java.nio.file.Path):Map[String,(Long,Any)]={
    import scala.jdk.CollectionConverters.*
    val l=java.nio.file.Files.list(dir)
    try l.iterator.asScala.toList.map(f=>f.getFileName.toString->(java.nio.file.Files.getLastModifiedTime(f).toMillis,java.nio.file.Files.readAttributes(f,classOf[java.nio.file.attribute.BasicFileAttributes]).fileKey)).toMap
    finally l.close()
  }
  test("a save writes only its own origin's file and the index, never the other origins' copies") {
    val dir=tempDir()
    try {
      val s=new ExecutionStorage(new ExecutionStorageStore.Files(dir,None))
      for(i<-1 to 5)s.write(s"https://site$i.example",sized(0,200000))
      val before=listing(dir)
      assert(before.size==6&&before.contains("index.json")) // five origins' files and the index
      Thread.sleep(20)
      s.write("https://site3.example",sized(1,300000))
      val after=listing(dir)
      val changed=after.keySet.filter(k=>after(k)!=before(k))
      assert(changed.size==2&&changed("index.json"),changed) // site 3's file (a new file moved into place) and the index alone
      assert(after.keySet==before.keySet)
      // owner-only, and read back from the files by a new store
      assert(java.nio.file.Files.getPosixFilePermissions(dir).toString=="[OWNER_READ, OWNER_WRITE, OWNER_EXECUTE]")
      assert(after.keySet.forall(n=>java.nio.file.Files.getPosixFilePermissions(dir.resolve(n)).toString=="[OWNER_READ, OWNER_WRITE]"))
      val reopened=new ExecutionStorage(new ExecutionStorageStore.Files(dir,None))
      assert(reopened.held.size==5)
      assert(reopened.read("https://site3.example")("revision").asLong==2&&reopened.read("https://site3.example")("local")("blob").asString.length==300000)
    }finally remove(dir)
  }
  test("a single-file profile's storage is moved into files once, as the store is first opened") {
    val dir=tempDir()
    try {
      // as 2.5.8 kept it: every origin's copy in the profile's `storage` field
      var legacy:Json=obj();val old=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),v=>legacy=v))
      old.write("https://a.example",write(0,"one"));old.write("https://b.example",write(0,"two"));old.write("https://b.example",write(1,"three"))
      val store=dir.resolve("profile.storage")
      val moved=new ExecutionStorage(new ExecutionStorageStore.Files(store,Some(legacy)))
      assert(moved.held==Set("https://a.example","https://b.example"))
      assert(moved.read("https://b.example")("local")("key")==str("three")&&moved.read("https://b.example")("revision").asLong==2)
      assert(listing(store).size==3)
      // the next save goes on from the moved revision, and a second open never moves the old field again (the index says it was moved)
      assert(moved.write("https://b.example",write(2,"four"))("revision").asLong==3)
      val again=new ExecutionStorage(new ExecutionStorageStore.Files(store,Some(legacy)))
      assert(again.read("https://b.example")("local")("key")==str("four"))
      // a copy no index names (a save cut short before its index) is removed as the store opens
      java.nio.file.Files.writeString(store.resolve("save-123.tmp"),"partial");java.nio.file.Files.writeString(store.resolve("f"*64+".json"),"{}")
      new ExecutionStorageStore.Files(store,None)
      assert(listing(store).size==3)
    }finally remove(dir)
  }
  test("the profile's ceiling drops the least recently used origins' files, across a reopen") {
    val dir=tempDir()
    try {
      var now=0L
      val one=ExecutionStorage.sizeOf(obj("local"->obj("blob"->str("x"*1000)),"databases"->arr(),"sessions"->obj("main"->obj()),"revision"->num(1),"used"->num(1)))
      def open()=new ExecutionStorage(new ExecutionStorageStore.Files(dir,None),originLimit=10000,profileLimit=one*3+10,clock=()=>{now+=1;now})
      val s=open()
      for(i<-1 to 3)s.write(s"https://o$i",sized(0,1000))
      // reopened: when each was used comes from the index; o1 read now, so o2 is the least recently used
      val t=open()
      t.read("https://o1")
      t.write("https://o4",sized(0,1000))
      assert(t.held==Set("https://o1","https://o3","https://o4"))
      assert(listing(dir).size==4) // three origins' files and the index: o2's file deleted
      val u=open()
      assert(u.held==Set("https://o1","https://o3","https://o4")&&u.read("https://o2")("revision").asLong==0)
      // o1's read was kept to the index with o4's save: o3 goes next
      u.write("https://o5",sized(0,1000))
      assert(u.held==Set("https://o1","https://o4","https://o5"))
    }finally remove(dir)
  }
  test("a gateway opening a single-file profile moves its storage out once and writes the profile without it") {
    val root=tempDir()
    try {
      var legacy:Json=obj();val old=new ExecutionStorage(new ExecutionStorageStore.Memory(obj(),v=>legacy=v))
      old.write("https://shop.example",write(0,"cart"))
      val id="0123456789abcdef0123456789abcdef"
      java.nio.file.Files.writeString(root.resolve("old.json"),fabric.io.JsonFormatter.Compact(obj("id"->str(id),"origins"->obj(),"cookies"->arr(),"url"->str(""),"storage"->legacy)))
      val gateway=new ExecutionGateway("http://127.0.0.1:9",Some(root))
      try {
        val opened=gateway.command(obj("op"->str("open"),"profile"->str("old")))
        gateway.command(obj("op"->str("close"),"id"->opened("id")))
      }finally gateway.stop()
      val profile=fabric.io.JsonParser(java.nio.file.Files.readString(root.resolve("old.json")))
      assert(profile.get("storage").isEmpty&&profile("id")==str(id))
      val moved=new ExecutionStorage(new ExecutionStorageStore.Files(root.resolve("old.storage"),None))
      assert(moved.read("https://shop.example")("local")("key")==str("cart")&&moved.read("https://shop.example")("revision").asLong==1)
    }finally remove(root)
  }
}
