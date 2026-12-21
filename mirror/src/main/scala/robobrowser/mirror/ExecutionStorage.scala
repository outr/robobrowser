package robobrowser.mirror

import fabric.*
import ExecutionStorageStore.Entry

/** A checkpoint written against a revision another executor (another tab, device or a document that left before it heard its answer) has since
  * replaced: the origin's current revision, so the writer can decide what to do with its pending data (execution-storage.js rebases it). */
final class ExecutionStorageConflict(val revision:Long) extends IllegalStateException(
  s"Storage conflict: another executor changed this origin (now at revision $revision); pending local data was retained")

/** Origin-scoped snapshots with optimistic concurrency. Only acknowledged snapshots are durable.
  *
  * Each origin's checkpoint may be up to `originLimit` (12 MiB, what one page may send); the profile holds up to `profileLimit` (512 MiB) of them.
  * Past that, the saved copies of the origins used least recently (saved or read) are dropped, oldest first, until the new one fits; never the origin
  * being written. A site whose copy was dropped starts again from revision 0: its page's next save is answered 409 and it writes its own storage again
  * (execution-storage.js), so nothing stops saving for every site of a profile once its sites add up (2.5.8; the 12 MiB limit was the whole
  * profile's before). Each copy is kept by `store` (2.5.9: a file per origin and an index, `ExecutionStorageStore.Files`, for a profile). */
private[mirror] final class ExecutionStorage(store:ExecutionStorageStore,originLimit:Long=ExecutionStorage.OriginLimit,
                                             profileLimit:Long=ExecutionStorage.ProfileLimit,clock:()=>Long=()=>System.currentTimeMillis()) {
  /** When each origin was last read this run (kept to the index at the next save). */
  private var readAt=Map.empty[String,Long]
  private val empty=obj("revision"->num(0),"local"->obj(),"databases"->arr(),"sessions"->obj())
  def read(origin:String):Json=synchronized {
    store.load(origin) match {
      case Some(record)=>readAt=readAt.updated(origin,clock());record
      case None=>empty
    }
  }
  /** The origins whose saved copies the profile holds. */
  def held:Set[String]=synchronized {store.index.keySet}
  def write(origin:String,c:Json):Json=synchronized {
    val current=store.load(origin).getOrElse(empty)
    val namespace=c("namespace").asString
    require(namespace.matches("[A-Za-z0-9_-]{1,80}"),"Invalid storage namespace")
    def strings(value:Json):Unit={require(value.asObj.value.size<=10000,"Too many storage keys");value.asObj.value.foreach{case(k,v)=>require(k.length<=65536&&v.isInstanceOf[Str],"Invalid storage value")}}
    strings(c("local"));strings(c("session"))
    require(c("databases").asVector.size<=128,"Too many databases")
    val sessions=current("sessions").asObj.value.toMap.updated(namespace,c("session"))
    require(sessions.size<=128,"Too many session storage namespaces")
    val candidate=obj("local"->c("local"),"databases"->c("databases"),"sessions"->obj(sessions.toList*))
    def content(j:Json):Json=obj(j.asObj.value.toList.filterNot((k,_)=>k=="revision"||k=="used")*)
    if(content(candidate)==content(current))return current // A lost acknowledgement is safe to retry.
    if(c("revision")!=current("revision"))throw new ExecutionStorageConflict(current("revision").asLong)
    val now=clock()
    val next=obj((candidate.asObj.value.toList:+("revision"->num(current("revision").asLong+1)):+("used"->num(now)))*)
    val size=ExecutionStorage.sizeOf(next)
    require(size<=originLimit,s"Persistent browser storage for this origin exceeds ${originLimit/(1024*1024)} MiB")
    // what each other origin was last used (its save, or a read this run), and the least recently used dropped until this one fits in the profile
    val entries=store.index.map((o,e)=>o->e.copy(used=math.max(e.used,readAt.getOrElse(o,0L))))
    val others=(entries-origin).values.map(_.size).sum
    val dropped=(entries-origin).toList.sortBy(_._2.used).foldLeft((others,List.empty[String])) { case ((total,gone),(o,e)) =>
      if(total+size<=profileLimit)(total,gone)else(total-e.size,o::gone)
    }._2
    store.save(origin,next,(entries--dropped).updated(origin,Entry(current("revision").asLong+1,size,now)),dropped)
    readAt=readAt--dropped-origin
    next
  }
}

private[mirror] object ExecutionStorage {
  val OriginLimit:Long=12L*1024*1024
  val ProfileLimit:Long=512L*1024*1024
  def sizeOf(j:Json):Long=ExecutionStorageStore.bytesOf(j).length.toLong
}
