package com.rfp.service.documents

import com.rfp.service.matching.Answer
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Every fixed word the documents print, in English and Arabic.
 *
 * §7 lets a model phrase the remarks. Code does it here: there are six causes, the sentence is made of two values
 * that must not change, and the same revision has to come out the same twice.
 */
class Wording(language: String, digits: String) {
    val rtl: Boolean = language == "ar"
    private val arabicDigits = digits == "arabic"

    operator fun get(key: String): String = (TEXT[key] ?: error("No wording for '$key'")).let { if (rtl) it.second else it.first }

    /** For quantities, counts, dates and page numbers. Part numbers and values keep the digits they are printed with. */
    fun number(n: Any): String {
        val latin = if (n is BigDecimal) n.toPlainString() else n.toString()
        return if (arabicDigits) latin.map { if (it in '0'..'9') '٠' + (it - '0') else if (it == '.') '٫' else it }.joinToString("") else latin
    }

    fun date(d: LocalDate): String = number("%02d/%02d/%d".format(d.dayOfMonth, d.monthValue, d.year))

    /** Excel shows the same number in either digits. */
    val excelInteger: String get() = if (arabicDigits) "[$-2000401]#,##0.###" else "#,##0.###"

    fun verdict(v: Answer?): String = when (v) {
        Answer.COMPLIANT -> get("compliant")
        Answer.DEVIATION -> get("deviation")
        Answer.UNVERIFIABLE -> get("unverifiable")
        null -> get("not_offered")
    }

    fun label(r: DossierResult): String = TEXT["attr.${r.attr}"]?.let { get("attr.${r.attr}") } ?: r.label

    fun remark(r: DossierResult): String {
        val base = when (r.cause) {
            null -> if (r.verdict == Answer.COMPLIANT) "" else get("cause.product_missing_attr")
            else -> TEXT["cause.${r.cause}"]?.let { get("cause.${r.cause}") } ?: get("cause.other")
        }.replace("{required}", value(r.required)).replace("{offered}", value(r.offered.orEmpty()))
        return listOfNotNull(base.takeIf { it.isNotEmpty() }, get("informational").takeIf { r.informational }, get("untraced").takeIf { r.untraced }).joinToString(" ")
    }

    /** A value inside an Arabic sentence, kept in its own order. */
    private fun value(s: String): String = if (rtl) "$LRM$s$LRM" else s

    fun reason(code: String?): String = TEXT["reason.$code"]?.let { get("reason.$code") } ?: get("reason.none")

    fun outcome(line: DossierLine): String = when (line.outcome) {
        Outcome.PRODUCT -> listOfNotNull(line.product!!.make, line.product.mpn, line.product.name).distinct().joinToString(" · ")
        Outcome.NO_BID -> get("no_bid")
        Outcome.NOT_FOUND -> get("not_found")
    }

    /** The product, with a word about how old our knowledge of it is when that matters. */
    fun offered(line: DossierLine): String = listOfNotNull(outcome(line), stale(line)).joinToString("\n")

    fun stale(line: DossierLine): String? = line.product?.catalogChecked?.let { get("catalog_checked").replace("{date}", date(it)) }

    fun place(p: SourcePlace?): String = if (p == null) "" else listOfNotNull(
        p.file, p.page?.let { "${get("page_short")} ${number(it)}" }, p.sheet, p.cell ?: p.row?.takeIf { p.page == null }?.let { "${get("row")} ${number(it)}" },
        p.block?.let { "${get("block")} ${number(it)}" },
    ).joinToString(if (rtl) "، " else ", ")

    fun source(s: ValueSource?): String = when {
        s == null -> ""
        s.place != null -> place(s.place)
        else -> get("source.${s.provenance}")
    }

    fun blocker(b: Blocker): String = get("blocker.${b.code}") + if (b.lines.isEmpty()) "" else ": " + b.lines.joinToString(if (rtl) "، " else ", ")

    fun accessory(a: DossierAccessory): String = a.mpn + if (a.offered) "" else " (${get("accessory_missing")})"

    companion object {
        /** Reasons and causes the code can produce; `DocumentRenderingTest` holds this against the enums. */
        internal val TEXT: Map<String, Pair<String, String>> = mapOf(
            "matrix" to ("Compliance and deviation matrix" to "جدول المطابقة والانحرافات"),
            "quote" to ("Quotation" to "عرض الأسعار"),
            "draft" to ("DRAFT - NOT FOR SUBMISSION" to "مسودة - غير معدّة للتقديم"),
            "submittal" to ("Technical submittal" to "التقديم الفني"),
            "report" to ("Matching report" to "تقرير المطابقة"),
            "contents" to ("Contents" to "المحتويات"),
            "schedule" to ("Schedule of offered items" to "جدول البنود المعروضة"),
            "cut_sheets" to ("Data sheets" to "النشرات الفنية"),
            "cut_sheet" to ("Data sheet page" to "صفحة النشرة"),
            "deviation_schedule" to ("Deviation schedule" to "جدول الانحرافات"),
            "no_deviations" to ("There are no deviations: every stated requirement is confirmed for every offered product." to "لا توجد انحرافات: جميع المتطلبات المذكورة مؤكدة لكل منتج معروض."),
            "gap_report" to ("Gap report" to "تقرير النواقص"),
            "gap_intro" to ("Items that are not offered, and points that could not be confirmed." to "بنود غير معروضة ونقاط لم يتسنَّ تأكيدها."),
            "no_gaps" to ("There are no gaps." to "لا توجد نواقص."),
            "gap" to ("What is missing" to "ما هو الناقص"),
            "gap.no_sheet" to ("No data sheet is attached" to "لا توجد نشرة فنية مرفقة"),
            "gap.unconfirmed" to ("Cannot be confirmed" to "لا يمكن تأكيده"),
            "gap.accessory" to ("Needed with it and not offered" to "مطلوب معه وغير معروض"),
            "trail" to ("Source trail" to "سجل المصادر"),
            "trail_intro" to ("Where each item stands in the tender, and where each offered value was read." to "موضع كل بند في العطاء، ومصدر كل قيمة معروضة."),
            "tender_place" to ("Place in the tender" to "الموضع في العطاء"),
            "fingerprint" to ("Fingerprint of this revision's content" to "بصمة محتوى هذه المراجعة"),
            "page" to ("Page" to "صفحة"),
            "of" to ("of" to "من"),
            "draft_because" to ("This is a draft because:" to "هذه مسودة للأسباب التالية:"),
            "project" to ("Project" to "المشروع"),
            "reference" to ("Reference" to "المرجع"),
            "client" to ("Client" to "العميل"),
            "consultant" to ("Consultant" to "الاستشاري"),
            "bidder" to ("Submitted by" to "مقدّم من"),
            "revision" to ("Revision" to "المراجعة"),
            "date" to ("Date" to "التاريخ"),
            "tender_file" to ("Tender document" to "وثيقة العطاء"),
            "item" to ("Item" to "البند"),
            "description" to ("Description" to "الوصف"),
            "as_printed" to ("As printed in the tender" to "كما ورد في العطاء"),
            "qty" to ("Qty" to "الكمية"),
            "unit" to ("Unit" to "الوحدة"),
            "make_mpn" to ("Make and part number" to "الصانع ورقم القطعة"),
            "product" to ("Product" to "المنتج"),
            "offered_product" to ("Offered product" to "المنتج المعروض"),
            "verdict" to ("Compliance" to "المطابقة"),
            "deviations" to ("Deviations and open points" to "الانحرافات والنقاط المعلّقة"),
            "alternates" to ("Alternatives" to "البدائل"),
            "unit_price" to ("Unit price" to "سعر الوحدة"),
            "total" to ("Total" to "الإجمالي"),
            "decision" to ("Decision" to "القرار"),
            "decision.offer" to ("Offer" to "تقديم"),
            "decision.alternative" to ("Offer alternative" to "تقديم بديل"),
            "decision.no_bid" to ("No bid" to "عدم التسعير"),
            "also_needed" to ("Also needed" to "مطلوب أيضًا"),
            "accessory_missing" to ("not offered by the chosen suppliers" to "غير متوفر لدى المورّدين المختارين"),
            "flags" to ("Flags" to "تنبيهات"),
            "flag.review" to ("Requirement not checked yet" to "المتطلب لم يُراجع بعد"),
            "flag.undecided" to ("Product not confirmed by a person" to "المنتج لم يؤكده شخص"),
            "flag.withdrawn" to ("Product no longer offered" to "المنتج لم يعد معروضًا"),
            "flag.safety" to ("Safety-related deviation" to "انحراف متعلق بالسلامة"),
            "catalog_checked" to ("The supplier's catalog was last checked on {date}" to "آخر تحقق من كتالوج المورّد كان بتاريخ {date}"),
            "flag.untraced" to ("A value has no source on file" to "توجد قيمة بلا مصدر محفوظ"),
            "requirement" to ("Requirement" to "المتطلب"),
            "required" to ("Required" to "المطلوب"),
            "offered" to ("Offered" to "المعروض"),
            "remark" to ("Remark" to "ملاحظة"),
            "source" to ("Source" to "المصدر"),
            "compliant" to ("Compliant" to "مطابق"),
            "deviation" to ("Deviation" to "انحراف"),
            "unverifiable" to ("Cannot be confirmed" to "لا يمكن التأكد"),
            "not_offered" to ("Not offered" to "غير معروض"),
            "no_bid" to ("Not quoted" to "لم يُسعَّر"),
            "not_found" to ("No suitable product" to "لا يوجد منتج مناسب"),
            "nothing_to_check" to ("The line states nothing that can be checked" to "لا يذكر البند ما يمكن التحقق منه"),
            "page_short" to ("p." to "ص"),
            "row" to ("row" to "صف"),
            "block" to ("part" to "جزء"),
            "attr.mpn" to ("Part number" to "رقم القطعة"),
            "attr.name" to ("Product named" to "المنتج المسمّى"),
            "attr.brand" to ("Make" to "الصانع"),
            "cause.product_missing_attr" to ("The manufacturer's data on file does not state this." to "البيانات المتوفرة من الصانع لا تذكر ذلك."),
            "cause.no_attribute_def" to ("This property cannot be compared automatically." to "لا يمكن مقارنة هذه الخاصية آليًا."),
            "cause.value_not_comparable" to ("The two values cannot be compared." to "لا يمكن مقارنة القيمتين."),
            "cause.below_requirement" to ("Offered {offered}, below the required {required}." to "المعروض {offered} أقل من المطلوب {required}."),
            "cause.above_limit" to ("Offered {offered}, above the limit {required}." to "المعروض {offered} يتجاوز الحد {required}."),
            "cause.wrong_value" to ("Offered {offered} instead of {required}." to "المعروض {offered} بدلًا من {required}."),
            "cause.other" to ("Needs to be checked." to "يحتاج إلى تحقق."),
            "informational" to ("For information only." to "للعلم فقط."),
            "untraced" to ("No source on file for this value." to "لا يوجد مصدر محفوظ لهذه القيمة."),
            "source.human" to ("Entered by our engineer" to "أدخلها مهندسنا"),
            "source.decoder" to ("Read from the part number" to "مستخرجة من رقم القطعة"),
            "reason.none" to ("No product was chosen" to "لم يتم اختيار منتج"),
            "reason.brand_not_carried" to ("The required make is not carried" to "الصانع المطلوب غير متوفر لدينا"),
            "reason.no_compliant_product" to ("No product meets the requirements" to "لا يوجد منتج يحقق المتطلبات"),
            "reason.no_product_in_class" to ("No product of this kind is carried" to "لا يتوفر منتج من هذا النوع"),
            "reason.ruled_out" to ("Excluded by a company rule" to "مستبعد بموجب قاعدة معتمدة"),
            "reason.class_uncertain" to ("It is not clear what kind of product is asked for" to "نوع المنتج المطلوب غير واضح"),
            "reason.requirements_set_aside" to ("The closest product, which does not meet every requirement" to "أقرب منتج، ولا يحقق جميع المتطلبات"),
            "reason.nothing_to_check" to ("The line states nothing that can be checked" to "لا يذكر البند ما يمكن التحقق منه"),
            "reason.named_product_deviates" to ("The named product differs from the stated requirements" to "المنتج المسمّى يختلف عن المتطلبات المذكورة"),
            "reason.named_product_unconfirmed" to ("Not every requirement can be confirmed for the named product" to "لا يمكن تأكيد جميع المتطلبات للمنتج المسمّى"),
            "reason.no_confident_choice" to ("No product stands out as the right one" to "لا يوجد منتج يمكن ترجيحه بثقة"),
            "blocker.details_missing" to ("The project name or the bidder is missing" to "اسم المشروع أو مقدّم العرض غير مذكور"),
            "blocker.no_lines" to ("The tender has no items" to "لا توجد بنود في العطاء"),
            "blocker.letter_missing" to ("There is no cover letter yet" to "لا يوجد خطاب تقديم بعد"),
            "blocker.letter_unapproved" to ("Nobody has approved the cover letter" to "لم يعتمد أحد خطاب التقديم"),
            "blocker.letter_outdated" to ("The tender has changed since the cover letter was approved" to "تغيّر العطاء منذ اعتماد خطاب التقديم"),
            "letter" to ("Cover letter" to "خطاب التقديم"),
            "letter.to" to ("To" to "السادة"),
            "letter.attention" to ("Attention" to "عناية"),
            "letter.subject" to ("Subject" to "الموضوع"),
            "letter.sincerely" to ("Yours faithfully," to "وتفضلوا بقبول فائق الاحترام،"),
            "letter.this_project" to ("this project" to "هذا المشروع"),
            "letter.open" to ("We are pleased to submit our technical offer for {project}." to "يسرّنا أن نقدّم عرضنا الفني لمشروع {project}."),
            "letter.reference" to ("Your reference is {reference}." to "رقم مرجعكم: {reference}."),
            "letter.count" to ("The tender has {items} items, of which we offer {offered}." to "عدد بنود العطاء: {items}، وعدد البنود التي نقدّمها: {offered}."),
            "letter.makes" to ("The products are by {makes}." to "المنتجات من صنع: {makes}."),
            "letter.all_compliant" to ("Every offered product meets the stated requirements, as shown item by item in the attached documents." to "جميع المنتجات المعروضة تحقق المتطلبات المذكورة، كما هو مبيّن لكل بند في الوثائق المرفقة."),
            "letter.compliant" to ("Items that meet all stated requirements: {n}." to "بنود تحقق جميع المتطلبات المذكورة: {n}."),
            "letter.deviations" to ("Items with deviations: {n}. They are listed in the deviation schedule." to "بنود فيها انحرافات: {n}، وهي مدرجة في جدول الانحرافات."),
            "letter.unconfirmed" to ("Items with points still to be confirmed: {n}. They are listed in the gap report." to "بنود فيها نقاط لم تتأكد بعد: {n}، وهي مدرجة في تقرير النواقص."),
            "letter.not_offered" to ("Items we do not offer: {n}. The gap report gives the reasons." to "بنود لا نقدّمها: {n}، وأسبابها في تقرير النواقص."),
            "letter.close" to ("We remain at your disposal for any clarification." to "ونحن على استعداد لتقديم أي توضيح."),
            "blocker.requirement_in_review" to ("Requirements still to be checked, items" to "متطلبات لم تُراجع بعد، البنود"),
            "blocker.undecided" to ("Products nobody has confirmed, items" to "منتجات لم يؤكدها أحد، البنود"),
            "blocker.product_withdrawn" to ("Products no longer offered, items" to "منتجات لم تعد معروضة، البنود"),
            "blocker.value_untraced" to ("Values without a source on file, items" to "قيم بلا مصدر محفوظ، البنود"),
        )
    }
}
