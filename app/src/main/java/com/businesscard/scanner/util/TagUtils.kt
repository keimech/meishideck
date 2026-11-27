package com.businesscard.scanner.util

/**
 * カンマ区切りタグ文字列の解析・正規化・追加・削除・マージを担うユーティリティ。
 */
object TagUtils {

    /** クラウド Gemini API で解析完了済みの名刺に自動付与するタグ */
    const val TAG_CLOUD_PARSED = "Gemini解析済"

    /**
     * クラウド Gemini API で解析済みタグが付与されているかを判定する。
     */
    fun isCloudParsed(raw: String): Boolean =
        parse(raw).any { it.equals(TAG_CLOUD_PARSED, ignoreCase = true) }

    /**
     * クラウド Gemini API 解析済みタグを重複なしで付与する。
     */
    fun markCloudParsed(raw: String): String =
        if (isCloudParsed(raw)) join(parse(raw)) else add(raw, TAG_CLOUD_PARSED)

    /**
     * カンマ区切りのタグ文字列をトリム・空要素除去・重複排除したリストに変換する。
     */
    fun parse(raw: String): List<String> =
        raw.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

    /**
     * 複数のタグ文字列（例: 全連絡先の tags カラム）から一意かつ昇順ソートされたタグ一覧を生成する。
     */
    fun parseAllSorted(rawList: Iterable<String>): List<String> =
        rawList.flatMap { parse(it) }
            .distinct()
            .sorted()

    /**
     * タグ一覧を正規化されたカンマ区切り文字列へ結合する。
     */
    fun join(tags: Iterable<String>): String =
        tags.map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(",")

    /**
     * 既存タグ文字列に新しいタグを重複なしで追加する。
     */
    fun add(raw: String, tag: String): String {
        val trimmed = tag.trim()
        if (trimmed.isBlank()) return join(parse(raw))
        return join(parse(raw) + trimmed)
    }

    /**
     * 既存タグ文字列から指定タグを除去する。
     */
    fun remove(raw: String, tag: String): String =
        join(parse(raw).filter { it != tag })

    /**
     * 既存タグ文字列に追加タグ群を重複なしでマージする。
     */
    fun merge(raw: String, additional: Iterable<String>): String =
        join(parse(raw) + additional)
}
