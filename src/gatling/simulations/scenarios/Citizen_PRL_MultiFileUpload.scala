package scenarios

import io.gatling.core.Predef._
import io.gatling.http.Predef._
import utils.{CsrfCheck, Environment, Headers}

import io.gatling.commons.validation._

import java.nio.file.{Files, Paths}
import java.util.concurrent.ConcurrentHashMap

/*======================================================================================
* PRL Citizen - Multi-file document upload (applicant dashboard)
*
* Uses the citizen "Upload documents, applications and statements" journey:
*   document category -> has the court asked for this document -> before you submit ->
*   sharing your documents -> upload each file (one request per file) -> declaration -> submit
*
* The PRL upload page takes one file per request and lists every uploaded file before
* Continue. prl-citizen-frontend allows up to 20 files per category (MAX_DOCUMENT_LIMITS.DEFAULT)
* and up to 20,000,000 bytes per file (MAX_UPLOAD_BYTES), so a "20MB" test file must be
* under 20,000,000 bytes.
*
* Test files: real, approved files from src/gatling/resources/multiupload/ (checked first)
* or src/gatling/resources/.
*======================================================================================*/

object Citizen_PRL_MultiFileUpload {
  
  val prlURL = Environment.prlURL
  
  val MinThinkTime = Environment.minThinkTime
  val MaxThinkTime = Environment.maxThinkTime
  
  // Default files for a single-user run - override with -DmfuFiles
  val defaultFiles = Seq("7PageDoc.pdf", "120KB.pdf", "3MB.pdf")
  
  // prl-citizen-frontend limits (src/main/app/case/definition.ts)
  val MaxFilesPerCategory = 20
  val MaxUploadBytes = 20000000
  
  /*====================================================================================
  * File lists - "file[:count],..." e.g. "1MB.pdf:10,2MB.pdf:5,10MB.pdf:3"
  * Repeats get unique upload names (1MB_2.pdf, 1MB_3.pdf ...), as if the user picked
  * separate files. The bytes always come from the original file.
  *=====================================================================================*/
  
  private val ListEntry = """(.+?\.[A-Za-z0-9]+)\s*(?::\s*(\d+))?""".r
  private val uploadAliases = new ConcurrentHashMap[String, String]()   // upload name -> source file
  
  def filesFromList(list: String): Seq[String] = {
    val entries = list.split(",").map(_.trim).filter(_.nonEmpty).toSeq.map {
      case ListEntry(name, count) => (name.trim, Option(count).map(_.toInt).getOrElse(1))
      case other => throw new IllegalArgumentException(s"Invalid upload file entry '$other' - expected e.g. 1MB.pdf or 1MB.pdf:4")
    }
    val used = scala.collection.mutable.Set[String]()
    val files = entries.flatMap { case (source, count) =>
      val bytes = fileBytes(source) // fail fast at start-up if the file is missing
      if (bytes.length > MaxUploadBytes)
        throw new IllegalArgumentException(s"$source is ${bytes.length} bytes - PRL accepts at most $MaxUploadBytes bytes per file")
      val dot = source.lastIndexOf('.')
      val (base, ext) = (source.substring(0, dot), source.substring(dot))
      (1 to count).map { n =>
        var uploadName = if (n == 1) source else s"${base}_$n$ext"
        var extra = n
        while (used.contains(uploadName)) { extra += 1; uploadName = s"${base}_$extra$ext" }
        used += uploadName
        if (uploadName != source) uploadAliases.put(uploadName, source)
        uploadName
      }
    }
    if (files.size > MaxFilesPerCategory)
      throw new IllegalArgumentException(s"${files.size} files in '$list' - PRL accepts at most $MaxFilesPerCategory files per document category")
    files
  }
  
  private val resourceCache = new ConcurrentHashMap[String, Array[Byte]]()
  
  // Bytes for an upload name (repeated files map back to their original), loaded once and cached
  def fileBytes(fileName: String): Array[Byte] = {
    val source = Option(uploadAliases.get(fileName)).getOrElse(fileName)
    resourceCache.computeIfAbsent(source, (name: String) => loadResource(name))
  }
  
  // Looks in resources/multiupload/ first, then resources/ (classpath, then the source folder as a fallback)
  private def loadResource(name: String): Array[Byte] = {
    val candidates = Seq(s"multiupload/$name", name)
    val fromClasspath = candidates.iterator
      .flatMap(c => Option(getClass.getClassLoader.getResourceAsStream(c)))
      .map(in => try in.readAllBytes() finally in.close())
    if (fromClasspath.hasNext) fromClasspath.next()
    else candidates.map(c => Paths.get("src/gatling/resources", c)).find(p => Files.exists(p)) match {
      case Some(path) => Files.readAllBytes(path)
      case None => throw new IllegalArgumentException(s"Upload file not found in src/gatling/resources/multiupload or src/gatling/resources: $name")
    }
  }
  
  // Size bucket used in the upload request name, so the report shows response times per file size
  // e.g. 967,038 bytes -> "1MB", 10,762,150 bytes -> "10MB", 120 KB -> "120KB"
  def sizeLabel(bytes: Int): String =
    if (bytes >= 512 * 1024) s"${math.max(1L, math.round(bytes / (1024.0 * 1024.0)))}MB"
    else s"${math.max(1L, math.round(bytes / 1024.0))}KB"
  
  private def contentTypeFor(fileName: String): String = fileName.toLowerCase match {
    case f if f.endsWith(".pdf")                         => "application/pdf"
    case f if f.endsWith(".jpg") || f.endsWith(".jpeg")  => "image/jpeg"
    case f if f.endsWith(".png")                         => "image/png"
    case f if f.endsWith(".docx")                        => "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    case f if f.endsWith(".doc")                         => "application/msword"
    case _                                               => "application/octet-stream"
  }
  
  /*====================================================================================
  * Upload journey. Needs: a logged-in citizen linked to a case (RetrieveCase),
  * "mfuFiles" (Seq[String]) in the session, and docCategory, e.g. media-files.
  * Categories with the same pages as media-files: other-documents, medical-records,
  * letters-from-school, police-disclosures ... (not position/witness statements).
  *=====================================================================================*/
  
  def UploadDocuments(docCategory: String) =
    
    exec(http("PRL_MultiUpload_100_DocumentsUpload")
      .get(prlURL + "/applicant/documents/upload")
      .headers(Headers.navigationHeader)
      .check(substring("Select the type of document")))
      
      .pause(MinThinkTime, MaxThinkTime)
      
      .exec(http("PRL_MultiUpload_110_SelectDocumentCategory")
        .get(prlURL + s"/applicant/documents/upload/$docCategory/has-the-court-asked-for-this-documents")
        .headers(Headers.navigationHeader)
        .check(CsrfCheck.save)
        .check(substring("Has the court asked for this document")))
      
      .pause(MinThinkTime, MaxThinkTime)
      
      .group("PRL_MultiUpload_120_HasCourtAskedForDocumentYes") {
        exec(http("PRL_MultiUpload_120_005_HasCourtAskedForDocumentYes")
          .post(prlURL + s"/applicant/documents/upload/$docCategory/has-the-court-asked-for-this-documents")
          .headers(Headers.navigationHeader)
          .header("content-type", "application/x-www-form-urlencoded")
          .formParam("_csrf", "#{csrf}")
          .formParam("hasCourtAskedForThisDoc", "Yes")
          .formParam("onlyContinue", "true")
          .check(CsrfCheck.save)
          .check(substring("Before you submit a document")))
      }
      
      .pause(MinThinkTime, MaxThinkTime)
      
      .group("PRL_MultiUpload_130_DocumentSharingDetails") {
        exec(http("PRL_MultiUpload_130_005_DocumentSharingDetails")
          .post(prlURL + s"/applicant/documents/upload/$docCategory/document-sharing-details")
          .headers(Headers.navigationHeader)
          .header("content-type", "application/x-www-form-urlencoded")
          .formParam("_csrf", "#{csrf}")
          .formParam("onlyContinue", "true")
          .check(CsrfCheck.save)
          .check(substring("Sharing your documents")))
      }
      
      .pause(MinThinkTime, MaxThinkTime)
      
      .group("PRL_MultiUpload_140_SharingDocumentsNo") {
        exec(http("PRL_MultiUpload_140_005_SharingDocumentsNo")
          .post(prlURL + s"/applicant/documents/upload/$docCategory/sharing-your-documents")
          .headers(Headers.navigationHeader)
          .header("content-type", "application/x-www-form-urlencoded")
          .formParam("_csrf", "#{csrf}")
          .formParam("haveReasonForDocNotToBeShared", "No")
          .formParam("saveAndContinue", "true")
          .check(CsrfCheck.save)
          .check(substring("uploadDocumentFileUpload")))   // the upload page's file input
      }
      
      .pause(MinThinkTime, MaxThinkTime)
      
      // One upload request per file, as the citizen does: choose a file, Upload file, repeat
      .foreach("#{mfuFiles}", "mfuFile", "mfuFileIndex") {
        exec(session => session
          .set("mfuFileContentType", contentTypeFor(session("mfuFile").as[String]))
          .set("mfuFileSizeLabel", sizeLabel(fileBytes(session("mfuFile").as[String]).length)))
          
          .group("PRL_MultiUpload_150_UploadFile") {
            exec(http("PRL_MultiUpload_150_005_UploadFile_#{mfuFileSizeLabel}")   // e.g. ..._UploadFile_10MB
              .post(prlURL + s"/applicant/documents/upload/$docCategory/upload-your-documents?docCategory=$docCategory&_csrf=#{csrf}")
              .headers(Headers.navigationHeader)
              .bodyPart(ByteArrayBodyPart("uploadDocumentFileUpload", (session: Session) => fileBytes(session("mfuFile").as[String]).success)
                .fileName("#{mfuFile}")
                .contentType("#{mfuFileContentType}")
                .transferEncoding("binary"))
              .bodyPart(StringBodyPart("filename", "#{mfuFile}"))
              .bodyPart(StringBodyPart("uploadFile", "true"))
              .asMultipartForm
              .check(CsrfCheck.save)
              .check(css(".govuk-error-message").optional.saveAs("mfuUploadError"))
              .check(css(".govuk-error-message").notExists)                       // "Upload a file." / "Document could not be uploaded." / max documents
              .check(regex("""moj-multi-file-upload__delete""").count.saveAs("mfuListedFiles")))   // one Remove button per uploaded file
          }
          
          // The page lists every file uploaded so far - it must have grown by one
          .exec(session => {
            val expected = session("mfuFileIndex").as[Int] + 1
            val listed = session("mfuListedFiles").as[Int]
            if (listed < expected) {
              println(s"PRL multi-upload user ${session.userId} - ${session("mfuFile").as[String]}: page lists $listed files, expected $expected")
              session.markAsFailed
            } else session
          })   // a failed session leaves the scenario's exitBlockOnFail block, so the IDAM user is still deleted
          
          .pause(1)
      }
      
      .group("PRL_MultiUpload_160_UploadDocumentsSubmit") {
        exec(http("PRL_MultiUpload_160_005_UploadDocumentsSubmit")
          .post(prlURL + s"/applicant/documents/upload/$docCategory/upload-your-documents")
          .headers(Headers.navigationHeader)
          .header("content-type", "application/x-www-form-urlencoded")
          .formParam("_csrf", "#{csrf}")
          .formParam("declarationCheck", "")
          .formParam("declarationCheck", "declaration")
          .formParam("onlyContinue", "true")
          .check(substring("Document submitted")))
      }
      
      .pause(MinThinkTime, MaxThinkTime)
  
}