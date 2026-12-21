/* SPDX-License-Identifier: GPL-2.0 */
/* pid.codes non-unique 1209:0002 private tests ONLY. Never ship this build.
 * Fixed MS OS 1.0 responses for the already-authorized debug function.
 * Never enable the general FunctionFS OS descriptor parser. */
static bool linda_instance(const struct usb_function *f, const char *name)
{
	return f && f->fi && f->fi->group.cg_item.ci_name &&
		!strcmp(f->fi->group.cg_item.ci_name, name);
}

static int linda_winusb(struct usb_composite_dev *dev, u8 type, u8 request,
			u16 value, u16 index, u16 length, u8 *out)
{
	static const u8 os[] = {18, 3, 'M',0,'S',0,'F',0,'T',0,'1',0,'0',0,'0',0, 0x49,0};
	static const u8 compat[40] = {
		40,0,0,0, 0,1, 4,0, 1,0,0,0,0,0,0,0,
		4,1,'W','I','N','U','S','B'
	};
	static const char name[] = "DeviceInterfaceGUIDs";
	static const char guid[] = "{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}\0";
	u8 prop[146] = {146,0,0,0, 0,1, 5,0, 1,0, 136,0,0,0, 7,0,0,0, 42,0};
	struct usb_configuration *c;
	const u8 *src;
	unsigned int i, size;

	if (dev->desc.idVendor != cpu_to_le16(0x1209) ||
	    dev->desc.idProduct != cpu_to_le16(0x0002) ||
	    dev->desc.bDeviceClass != 0xef || dev->desc.bDeviceSubClass != 2 ||
	    dev->desc.bDeviceProtocol != 1 || dev->use_os_string ||
	    !list_is_singular(&dev->configs))
		return -EOPNOTSUPP;
	c = list_first_entry(&dev->configs, struct usb_configuration, list);
	if (c->next_interface_id != 5 || c->interface[0] != c->interface[1] ||
	    c->interface[2] != c->interface[3] ||
	    !linda_instance(c->interface[0], "uvc.linda") ||
	    !linda_instance(c->interface[2], "uac2.linda") ||
	    !linda_instance(c->interface[4], "ffs.adb"))
		return -EOPNOTSUPP;

	if (type == 0x80 && request == 6 && value == 0x03ee && !index) {
		src = os;
		size = sizeof(os);
	} else if (type == 0xc0 && request == 0x49 && !value && index == 4) {
		src = compat;
		size = sizeof(compat);
	} else if (type == 0xc1 && request == 0x49 && value == 4 && index == 5) {
		/* REG_MULTI_SZ, UTF-16LE. The final string is doubly terminated. */
		BUILD_BUG_ON(sizeof(name) != 21 || sizeof(guid) != 40);
		for (i = 0; i < sizeof(name); i++)
			prop[20 + i * 2] = name[i];
		prop[62] = 80;
		for (i = 0; i < sizeof(guid); i++)
			prop[66 + i * 2] = guid[i];
		src = prop;
		size = sizeof(prop);
	} else {
		return -EOPNOTSUPP;
	}
	if (length < size)
		size = length;
	memcpy(out, src, size);
	return size;
}
