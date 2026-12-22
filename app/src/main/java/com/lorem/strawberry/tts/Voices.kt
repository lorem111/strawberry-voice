package com.lorem.strawberry.tts

// Live Cartesia English voice catalog (verified against Cartesia API 2026-08-14 / sonic-3.6)
val availableCartesiaVoices = listOf(
    "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4" to "Skylar",
    "47c38ca4-5f35-497b-b1a3-415245fb35e1" to "Daniel",
    "5f21130c-c643-4e44-8d24-e0a63f32e4e2" to "Linnea",
    "86faee7e-bf54-4293-bd90-076138544609" to "Paige",
    "62ae83ad-4f6a-430b-af41-a9bede9286ca" to "Gemma (British)",
    "6c6e47ac-862e-45ed-9c18-4b5882baa605" to "Jocelyn",
    "30894953-bcce-41fe-892c-15ce19c843ff" to "Parker",
    "ef191366-f52f-447a-a398-ed8c0f2943a1" to "Archie (British)",
    "9626c31c-bec5-4cca-baa8-f8ba9e84c8bc" to "Jacqueline",
    "6385d6e7-e385-4693-b2b6-c76260452d71" to "Colleen",
    "b24f41fd-00a3-4cd8-992a-a0c9f13f3ef1" to "Clive",
    "2a12b36c-7f9b-4c3a-9f7a-72731b15323a" to "Ella",
    "55f006ff-520f-4413-8c01-b37d4555b194" to "Dalton",
    "12e85709-099c-480a-ba3e-875c41a9611a" to "Arlo (Australian)",
    "630ed21c-2c5c-41cf-9d82-10a7fd668370" to "Corey",
    "0dbf0e38-5ffc-4074-a498-f9bc6a002ac0" to "Alvin",
    "aedba0db-d65d-408e-b146-72f62c2ce30c" to "Simone",
    "a825d201-a75b-4b03-8edb-3bf4471008cf" to "Rashad",
    "a33f7a4c-100f-41cf-a1fd-5822e8fc253f" to "Lauren",
    "e7cc2b3d-b862-49a1-ac63-cb578c74daa1" to "Wendy",
    "d6a09f6b-89cd-4858-b1a3-c4137e37e799" to "Carly",
    "b6818e33-e03d-4cc1-84fa-5774709ee8ab" to "Giselle",
    "6665c84e-f686-4169-bc82-9f24ddeffed3" to "Brynn",
    "8d221fd0-24b1-4b60-abb2-6f383f299272" to "Danica",
    "f9846bf1-f1df-4502-b07d-d1d6bfe7a107" to "Bethany",
    "c46cf1f6-49a1-4d67-9a57-ff859a4046d3" to "Cora",
    "aa2cafe9-97ba-4052-ac3c-875000f95212" to "Zander",
    "f786b574-daa5-4673-aa0c-cbe3e8534c02" to "Katie",
    "6c756032-11c3-4be8-a120-74f9673fb700" to "Harlow",
    "33d406dd-ff6f-4be7-a7f5-8b1ba183b3e4" to "Nandi",
    "7348f896-8516-4382-9c8f-ad2aee1ffedc" to "Naledi",
    "273f9ef7-9fc2-4def-88bb-ab108c6249ca" to "Julia",
    "a5136bf9-224c-4d76-b823-52bd5efcffcc" to "Jameson",
    "e8e5fffb-252c-436d-b842-8879b84445b6" to "Cathy",
    "8d673f7e-4a22-47fd-973a-ead9a85b7187" to "Lindiwe",
    "8c254787-4eb4-4577-bd3d-fb3c273baea2" to "Rowan",
    "5ee9feff-1265-424a-9d7f-8e4d431a12c7" to "Ronald",
    "3a01612e-07da-4a85-bba8-ce10481df477" to "Gareth",
    "391f4c0a-f1a8-4c21-9aa2-7a07f0a4b0dc" to "Bronte",
    "1fcd23d0-bf12-4896-8f60-4f21ef5c9b98" to "Austin",
    "5241b0aa-3c09-479d-b0b8-a6ec68daef5e" to "Brielle",
    "5568a7df-e5ab-4442-9fae-2e9ba1b15ad8" to "Quentin",
    "d7bf7d75-64b7-4c1e-86c0-79d647366587" to "Michelle",
    "25d7abcb-4d6d-4aca-adce-8a1c85620c8b" to "Jessica",
    "d1d9c946-7cfc-4378-85a4-07d09827cb7e" to "Jolene",
    "87286a8d-7ea7-4235-a41a-dd9fa6630feb" to "Henry",
)

object CartesiaVoices {
    const val DEFAULT = "db6b0ed5-d5d3-463d-ae85-518a07d3c2b4" // Skylar

    private val validIds: Set<String> = availableCartesiaVoices.map { it.first }.toSet()
    private val namesById: Map<String, String> = availableCartesiaVoices.toMap()

    fun isValid(id: String?): Boolean = !id.isNullOrBlank() && validIds.contains(id)

    fun resolveValid(id: String?): String = if (isValid(id)) id!! else DEFAULT

    fun displayName(id: String?): String? = id?.let { namesById[it] }
}
