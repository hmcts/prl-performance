package utils

import io.gatling.core.Predef._
import io.gatling.core.structure.ChainBuilder
import io.gatling.http.Predef._

import java.nio.file.{Files, Paths}
import scala.util.Random

/*======================================================================================
* PRL citizen multi-file document upload
*
* PRL citizens upload documents one file at a time on the "upload your documents" page:
* each file is posted with uploadFile=true and appears in the list (with a "Remove" link),
* and the citizen can upload further files before pressing Continue.
* This helper uploads several files that way, one request per file.
======================================================================================*/

object MultiUpload {

  val MinThinkTime = Environment.minThinkTime
  val MaxThinkTime = Environment.maxThinkTime

  val folder = "multiupload"

  val enabled: Boolean = System.getProperty("multiUpload", "off").trim.equalsIgnoreCase("on")
  val filesArg: String = System.getProperty("uploadFiles", "").trim
  val profileCountsArg: String = System.getProperty("uploadProfileCounts", "LIGHT:40,MEDIUM:20,HEAVY:6,MAX:0").trim

  // Files per profile ("file:count"). MAX needs an approved 20MB.pdf in resources/multiupload/
  val profileDefinitions: Map[String, String] = Map(
    "LIGHT"  -> "1MB.pdf:3",                                  //  3 files,  ~3 MB
    "MEDIUM" -> "1MB.pdf:5,2MB.pdf:3,5MB.pdf:2",              // 10 files, ~21 MB
    "HEAVY"  -> "1MB.pdf:10,2MB.pdf:5,10MB.pdf:3,5MB.pdf:1",  // 19 files, ~58 MB
    "MAX"    -> "10MB.pdf:10,20MB.pdf:10")                    // 20 files, ~300 MB

  /*------------------------------------------------------------------------------------
  * Files
  ------------------------------------------------------------------------------------*/

  private def fileSize(name: String): Long = {
    val resource = Option(getClass.getClassLoader.getResource(s"$folder/$name"))
    resource.map(_.openConnection().getContentLengthLong).filter(_ >= 0).getOrElse {
      val path = Paths.get("src/gatling/resources", folder, name)
      if (Files.exists(path)) Files.size(path)
      else throw new IllegalArgumentException(s"Upload file not found: src/gatling/resources/$folder/$name")
    }
  }

  def sizeLabel(bytes: Long): String =
    if (bytes >= 1048576) s"${math.round(bytes / 1048576.0)}MB" else s"${math.max(1, math.round(bytes / 1024.0))}KB"

  private def contentTypeFor(name: String): String = name.toLowerCase match {
    case n if n.endsWith(".pdf") => "application/pdf"
    case n if n.endsWith(".jpg") || n.endsWith(".jpeg") => "image/jpeg"
    case n if n.endsWith(".png") => "image/png"
    case n if n.endsWith(".docx") => "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    case n if n.endsWith(".doc") => "application/msword"
    case _ => "application/octet-stream"
  }

  // One upload: path (classpath), name sent to PRL, size suffix for the request name
  private def item(path: String, name: String, suffix: String): Map[String, String] =
    Map("path" -> path, "name" -> name, "suffix" -> suffix)

  // "1MB.pdf:3,2MB.pdf" -> 1MB.pdf, 1MB_2.pdf, 1MB_3.pdf, 2MB.pdf
  def filesFromList(list: String): Seq[Map[String, String]] = {
    val entries = list.split(",").map(_.trim).filter(_.nonEmpty).toSeq.map { entry =>
      entry.split(":").map(_.trim) match {
        case Array(file) => (file, 1)
        case Array(file, count) => (file, count.toInt)
        case _ => throw new IllegalArgumentException(s"Invalid upload file entry '$entry' - expected e.g. 1MB.pdf:3")
      }
    }
    val seen = scala.collection.mutable.Map[String, Int]().withDefaultValue(0)
    entries.flatMap { case (file, count) =>
      val suffix = "_" + sizeLabel(fileSize(file))
      val (base, ext) = file.lastIndexOf('.') match {
        case -1 => (file, "")
        case i => (file.substring(0, i), file.substring(i))
      }
      (1 to count).map { _ =>
        seen(file) += 1
        val name = if (seen(file) == 1) file else s"${base}_${seen(file)}$ext"
        item(s"$folder/$file", name, suffix)
      }
    }
  }

  // Existing single upload (multiUpload off) - same file and request name as before
  val singleUpload: Seq[Map[String, String]] = Seq(item("PRL-ScreenShot.jpg", "PRL-ScreenShot.jpg", ""))

  /*------------------------------------------------------------------------------------
  * Profiles (only resolved when multiUpload=on)
  ------------------------------------------------------------------------------------*/

  lazy val profileCounts: Seq[(String, Int)] =
    profileCountsArg.split(",").map(_.trim).filter(_.nonEmpty).toSeq.map { entry =>
      entry.split(":").map(_.trim) match {
        case Array(name, count) if profileDefinitions.contains(name.toUpperCase) => (name.toUpperCase, count.toInt)
        case _ => throw new IllegalArgumentException(
          s"Invalid -DuploadProfileCounts entry '$entry' - expected e.g. LIGHT:40 using ${profileDefinitions.keys.mkString("/")}")
      }
    }.filter(_._2 > 0)

  lazy val profileFiles: Map[String, Seq[Map[String, String]]] =
    profileCounts.map { case (name, _) =>
      try name -> filesFromList(profileDefinitions(name))
      catch { case e: IllegalArgumentException => throw new IllegalArgumentException(
        s"Upload profile $name: ${e.getMessage}. Add the file or set $name:0 in -DuploadProfileCounts", e) }
    }.toMap

  // The mix in a fixed shuffled order, repeated for as many users as the test needs
  lazy val profileOrder: Seq[String] = {
    val order = new Random(20261202).shuffle(profileCounts.flatMap { case (name, count) => Seq.fill(count)(name) })
    if (order.isEmpty) throw new IllegalArgumentException(
      s"-DuploadProfileCounts=$profileCountsArg gives no users - at least one profile needs a count above 0")
    order
  }

  lazy val fixedFiles: Seq[Map[String, String]] = filesFromList(filesArg)

  lazy val profileFeeder: Iterator[Map[String, Any]] =
    if (filesArg.nonEmpty) Iterator.continually(Map("uploadProfile" -> "CUSTOM", "uploadFiles" -> fixedFiles))
    else Iterator.continually(profileOrder).flatten.map(p => Map("uploadProfile" -> p, "uploadFiles" -> profileFiles(p)))

  // Validates the files at start-up and prints the mix (call from the simulation)
  def describe(): String =
    if (!enabled) "Multi upload OFF - single upload of PRL-ScreenShot.jpg (as before)"
    else if (filesArg.nonEmpty) s"Multi upload ON - every user uploads ${fixedFiles.size} files: ${fixedFiles.map(_("name")).mkString(", ")}"
    else {
      val users = profileCounts.map(_._2).sum
      val files = profileCounts.map { case (n, c) => c * profileFiles(n).size }.sum
      s"Multi upload ON - profile mix per $users users: " +
        profileCounts.map { case (n, c) => s"$n x $c (${profileFiles(n).size} files)" }.mkString(", ") +
        f" - average ${files.toDouble / profileOrder.size}%.1f files per user"
    }

  /*------------------------------------------------------------------------------------
  * The upload chain - replaces the single upload step in a citizen journey
  *   groupName   e.g. PRL_C100ApplicantDashboard_660_UploadDocument
  *   requestName e.g. PRL_C100ApplicantDashboard_660_005_UploadDocument
  *   url         the upload-your-documents URL (with docCategory and _csrf)
  ------------------------------------------------------------------------------------*/

  def uploadDocuments(groupName: String, requestName: String, url: String): ChainBuilder = {
    val chooseFiles: ChainBuilder =
      if (enabled) feed(profileFeeder)
      else exec(_.set("uploadFiles", singleUpload))

    val contentType = if (enabled) "application/pdf" else "image/jpeg"

    chooseFiles
      .foreach("#{uploadFiles}", "uploadItem", "uploadIndex") {
        group(groupName) {
          exec(http(requestName + "#{uploadItem.suffix}")
            .post(url)
            .headers(Headers.navigationHeader)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Content-Type", "multipart/form-data")
            .bodyPart(RawFileBodyPart("uploadDocumentFileUpload", "#{uploadItem.path}")
              .contentType(contentType)
              .fileName("#{uploadItem.name}")
              .transferEncoding("binary"))
            .asMultipartForm
            .formParam("filename", "#{uploadItem.name}")
            .formParam("uploadFile", "true")
            .check(CsrfCheck.save)
            .check(substring("Remove")))
        }
        .pause(MinThinkTime, MaxThinkTime)
      }
  }
}
