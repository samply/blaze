Extension: OmittedBinarySize
Id: omitted-binary-size
Title: "Omitted Binary Size"
Description: "The size in bytes of binary content Blaze omitted from a response, because the client asked with the preference `blaze.max-binary-size` to omit content larger than a given size. The `base64Binary` element has no value in that case and carries this extension instead. The resource containing the element is tagged `SUBSETTED`."
* ^status = #active
* ^context[0].type = #element
* ^context[0].expression = "base64Binary"
* value[x] only unsignedInt
