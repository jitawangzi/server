package cn.game.util;

import java.io.CharArrayReader;
import java.io.File;
import java.io.InputStream;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Properties;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Comment;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * <p>
 * Title: XmlUtils
 * </p>
 * <p>
 * Description: XML
 * </p>
 * <p>
 * Copyright: Copyright (c) 2008
 * </p>
 * 
 * @author bluesky
 * @version 1.0
 */
public class XmlUtils {

	private static final Logger log = LoggerFactory.getLogger(XmlUtils.class);
	private static final String BR = System.getProperty("line.separator");

	/**
	 * 构造带完整 XXE/DTD 防护及有界属性上限的 {@link DocumentBuilderFactory}。
	 *
	 * @return 安全配置的解析器工厂
	 * @throws Exception 特性设置失败时抛出
	 */
	private static DocumentBuilderFactory newSecureDocumentBuilderFactory() throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		factory.setXIncludeAware(false);
		factory.setExpandEntityReferences(false);
		try {
			factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
			factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
		} catch (IllegalArgumentException ignored) {
			// 非 JDK 默认 XML 解析器可能不支持外部访问属性
		}
		// JDK 24/25 将 elementAttributeLimit 默认阈值收紧至 200，本地配表 GlobalConst.xml 单节点超 250 属性；
		// 仅将 elementAttributeLimit 放宽至有界上限，保持实体展开相关限制为 JDK 安全默认值。
		try {
			factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/elementAttributeLimit", "10000");
		} catch (IllegalArgumentException ignored) {
			// 非 JDK 默认 XML 解析器可能不支持 Oracle JAXP 属性
		}
		return factory;
	}

	public static Document load(String xmlfile) throws Exception {
		DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
		factory.setIgnoringComments(false);
		factory.setIgnoringElementContentWhitespace(false);
		factory.setValidating(false);
		factory.setCoalescing(true);
		DocumentBuilder builder = factory.newDocumentBuilder();

		return builder.parse(xmlfile);
	}
	public static Document load(InputStream inputStream) throws Exception {
		DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
		factory.setIgnoringComments(false);
		factory.setIgnoringElementContentWhitespace(false);
		factory.setValidating(false);
		factory.setCoalescing(true);
		DocumentBuilder builder = factory.newDocumentBuilder();

		return builder.parse(inputStream);
	}

	/**
	 * load a xml file from OS file system and interpret it into a Document no
	 * charset limited
	 * 
	 * @param xmlfile
	 *            String
	 * @return Document
	 * @throws Exception
	 */
	public static Document load(File xmlfile) throws Exception {
		DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
		factory.setIgnoringComments(false);
		factory.setIgnoringElementContentWhitespace(false);
		factory.setValidating(false);
		factory.setCoalescing(true);
		DocumentBuilder builder = factory.newDocumentBuilder();

		return builder.parse(xmlfile);
	}

	public static boolean isXml(String file) {
		if (file.toLowerCase().endsWith("xml")) {
			return true;
		} else {
			return false;
		}
	}

	public static boolean isDat(String file) {
		if (file.toLowerCase().endsWith("dat")) {
			return true;
		} else {
			return false;
		}
	}

	/**
	 * load a String without the title tag of xml into a Document
	 * 
	 * @param domContent
	 *            String
	 * @return Document
	 * @throws Exception
	 */
	public static Document loadStringWithoutTitle(String domContent) throws Exception {
		domContent = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" + BR + domContent;
		return XmlUtils.loadString(domContent);
	}

	/**
	 * load a String with a title tag of xml into a Document
	 * 
	 * @param domContent
	 *            String
	 * @return Document
	 * @throws Exception
	 */
	public static Document loadString(String domContent) throws Exception {
		DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
		factory.setIgnoringComments(false);
		factory.setIgnoringElementContentWhitespace(false);
		factory.setValidating(false);
		factory.setCoalescing(false);
		DocumentBuilder builder = factory.newDocumentBuilder();

		char[] chars = new char[domContent.length()];
		domContent.getChars(0, domContent.length(), chars, 0);
		InputSource is = new InputSource(new CharArrayReader(chars));
		return (builder.parse(is));
	}

	/**
	 * @param parent
	 *            Element
	 * @param name
	 *            String
	 * @return String
	 */
	public static String getChildText(Element parent, String name) {
		Element e = getChildByName(parent, name);
		if (e == null) {
			return "";
		}
		return getText(e);
	}

	/**
	 * 
	 * @param e
	 * @param name
	 * @return
	 */
	public static String[] getChildrenText(Element e, String name) {
		NodeList nl = e.getChildNodes();
		int max = nl.getLength();
		LinkedList<String> list = new LinkedList<String>();
		for (int i = 0; i < max; i++) {
			Node n = nl.item(i);
			if (n.getNodeType() == Node.ELEMENT_NODE && n.getNodeName().equals(name)) {
				list.add(getText((Element) n));
			}
		}
		return list.toArray(new String[list.size()]);
	}

	/**
	 * 
	 * @param e
	 * @param name
	 * @return
	 */
	public static Element[] getChildrenByName(Element e, String name) {
		NodeList nl = e.getChildNodes();
		int max = nl.getLength();
		LinkedList<Node> list = new LinkedList<Node>();
		for (int i = 0; i < max; i++) {
			Node n = nl.item(i);
			if (n.getNodeType() == Node.ELEMENT_NODE && n.getNodeName().equals(name)) {
				list.add(n);
			}
		}
		return list.toArray(new Element[list.size()]);
	}

	public static List<Element> getChildren(Element e) {
		NodeList nl = e.getChildNodes();
		int max = nl.getLength();
		List<Element> list = new ArrayList<Element>();
		for (int i = 0; i < max; i++) {
			Node n = nl.item(i);
			if (n.getNodeType() == Node.ELEMENT_NODE) {
				list.add((Element) n);
			}
		}
		return list;
	}

	/**
	 * 
	 * @param e
	 * @param name
	 * @return
	 */
	public static Element getChildByName(Element e, String name) {
		Element[] list = getChildrenByName(e, name);
		if (list.length == 0) {
			return null;
		}
		if (list.length > 1) {
			throw new IllegalStateException("Too many (" + list.length + ") '" + name + "' elements found!");
		}
		return list[0];
	}

	/**
	 * 
	 * @param e
	 * @return
	 */
	public static String getText(Element e) {
		NodeList nl = e.getChildNodes();
		int max = nl.getLength();
		for (int i = 0; i < max; i++) {
			Node n = nl.item(i);
			if (n.getNodeType() == Node.TEXT_NODE) {
				return n.getNodeValue().trim();
			}
		}
		return "";
	}

	public static String getAttribute(Element e, String name) {
		return e.getAttribute(name);
	}
	public static int getAttributeInteger(Element e, String name) {
		String attr = e.getAttribute(name);
		return attr == null || attr.length() == 0 ? 0 : Integer.parseInt(attr);
	}
	public static boolean getAttributeBoolean(Element e, String name) {
		String attr = e.getAttribute(name);
		return attr == null || attr.length() == 0 ? false : Boolean.parseBoolean(attr);
	}

	/**
	 * get Int value
	 * 
	 * @param player
	 * @param title
	 * @return
	 */
	public static int getIntValue(Element e) {
		return Integer.valueOf(getText(e));
	}

	public static Long getLongValue(Element e) {
		return Long.valueOf(getText(e));
	}

	/**
	 * get byte value
	 * 
	 * @param player
	 * @param title
	 * @return
	 */
	public static byte getByteValue(Element e) {
		return Byte.valueOf(getText(e));
	}

	private static TransformerFactory newSecureTransformerFactory() throws Exception {
		TransformerFactory tf = TransformerFactory.newDefaultInstance();
		tf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		try {
			tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
			tf.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
		} catch (IllegalArgumentException ignored) {
			// 非 JDK 默认实现可能不支持外部访问属性
		}
		return tf;
	}

	/**
	 * 
	 * @param xmlfile
	 * @param doc
	 * @throws Exception
	 */
	public static void save(String xmlfile, Document doc) throws Exception {
		DOMSource doms = new DOMSource(doc);

		File f = new File(xmlfile);
		File dir = f.getParentFile();
		if (dir != null && !dir.exists()) {
			dir.mkdirs();
		}
		StreamResult sr = new StreamResult(f);

		try {
			TransformerFactory tf = newSecureTransformerFactory();
			Transformer t = tf.newTransformer();
			Properties properties = t.getOutputProperties();
			properties.setProperty(OutputKeys.ENCODING, "UTF-8");
			properties.setProperty(OutputKeys.INDENT, "yes");
			t.setOutputProperties(properties);
			t.transform(doms, sr);

		} catch (TransformerConfigurationException tce) {
			log.error("XmlUtils save configuration error: file={}", xmlfile, tce);
			throw tce;
		} catch (TransformerException te) {
			log.error("XmlUtils save transform error: file={}", xmlfile, te);
			throw te;
		}

	}

	/**
	 * create a blank Document.
	 * 
	 * @param rootElementName
	 *            String
	 * @return Document
	 * @throws Exception
	 */
	public static Document blankDocument(String rootElementName) throws Exception {
		DocumentBuilderFactory factory = newSecureDocumentBuilderFactory();
		factory.setIgnoringComments(false);
		factory.setIgnoringElementContentWhitespace(false);
		factory.setValidating(false);
		factory.setCoalescing(false);
		DocumentBuilder builder = factory.newDocumentBuilder();
		Document doc = builder.newDocument();
		Element root = doc.createElement(rootElementName);
		doc.appendChild(root);
		return doc;
	}

	public static Element createChild(Document doc, Element root, String name) {
		Element elem = doc.createElement(name);
		root.appendChild(elem);
		return elem;
	}

	public static void createChildText(Document doc, Element elem, String name, String value) {
		Element child = doc.createElement(name);
		child.appendChild(doc.createTextNode(value == null ? "" : value));
		elem.appendChild(child);
	}

	/**
	 * 
	 * @param doc
	 * @param elem
	 * @param name
	 * @param value
	 * @param comment
	 */
	public static void createChildTextWithComment(Document doc, Element elem, String name, String value, String comment) {
		Element child = doc.createElement(name);
		child.appendChild(doc.createTextNode(value == null ? "" : value));
		Comment c = doc.createComment(comment);
		elem.appendChild(c);
		elem.appendChild(child);

	}

	/**
	 * 
	 * @param doc
	 * @param elem
	 * @param comment
	 */
	public static void createComment(Document doc, Element elem, String comment) {
		Comment c = doc.createComment(comment);
		elem.appendChild(c);
	}

	public static void createOptionalChildText(Document doc, Element elem, String name, String value) {
		if (value == null || value.length() == 0) {
			return;
		}
		Element child = doc.createElement(name);
		child.appendChild(doc.createTextNode(value));
		elem.appendChild(child);
	}

	// static final FileExtFilter xmlFileExtFilter = new FileExtFilter(".xml");
	//
	// /**
	// * @return the xmlFileExtFilter
	// */
	// public static final FileExtFilter getXmlFileExtFilter() {
	// return xmlFileExtFilter;
	// }

	/**
	 * 
	 * @param doc
	 * @return
	 */
	public static String document2String(Document doc) {
		try {
			DOMSource domSource = new DOMSource(doc);
			StringWriter writer = new StringWriter();
			StreamResult result = new StreamResult(writer);
			TransformerFactory tf = newSecureTransformerFactory();
			Transformer transformer = tf.newTransformer();
			// transformer.setOutputProperty(OutputKeys.ENCODING, "utf-8");
			transformer.transform(domSource, result);
			return writer.toString();
		} catch (Exception ex) {
			log.error("XmlUtils document2String error", ex);
		}
		return null;
	}
}
