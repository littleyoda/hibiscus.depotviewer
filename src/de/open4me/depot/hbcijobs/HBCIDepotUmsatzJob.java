package de.open4me.depot.hbcijobs;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.rmi.RemoteException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

import org.kapott.hbci.GV_Result.GVRWPDepotUms;
import org.kapott.hbci.GV_Result.GVRWPDepotUms.Entry;
import org.kapott.hbci.GV_Result.GVRWPDepotUms.Entry.FinancialInstrument;
import org.kapott.hbci.GV_Result.GVRWPDepotUms.Entry.FinancialInstrument.Transaction;
import org.kapott.hbci.structures.TypedValue;

import de.open4me.depot.abruf.utils.PropHelper;
import de.open4me.depot.abruf.utils.Utils;
import de.open4me.depot.datenobj.DepotAktion;
import de.open4me.depot.datenobj.rmi.Umsatz;
import de.open4me.depot.tools.UmsatzHelper;
import de.willuhn.jameica.hbci.HBCI;
import de.willuhn.jameica.hbci.HBCIProperties;
import de.willuhn.jameica.hbci.rmi.HibiscusDBObject;
import de.willuhn.jameica.hbci.rmi.Konto;
import de.willuhn.jameica.hbci.rmi.Protokoll;
import de.willuhn.jameica.hbci.server.Converter;
import de.willuhn.jameica.hbci.server.KontoUtil;
import de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob;
import de.willuhn.jameica.plugin.PluginResources;
import de.willuhn.jameica.system.Application;
import de.willuhn.jameica.util.DateUtil;
import de.willuhn.logging.Logger;
import de.willuhn.util.ApplicationException;

/**
 * Job fuer "Umsatz-Abfrage".
 */
public class HBCIDepotUmsatzJob extends AbstractHBCIJob
{
	//	private final static Settings settings = Application.getPluginLoader().getPlugin(HBCI.class).getResources().getSettings();

	private Konto konto     = null;

	/**
	 * ct.
	 * @param konto Konto, fuer das die Umsaetze abgerufen werden sollen.
	 * @throws ApplicationException
	 * @throws RemoteException
	 */
	public HBCIDepotUmsatzJob(Konto konto) throws ApplicationException, RemoteException
	{
		try
		{
			PluginResources res = Application.getPluginLoader().getPlugin(HBCI.class).getResources();
			if (konto == null)
				throw new ApplicationException("Bitte wählen Sie ein Konto aus"); 

			if (konto.isNewObject())
				konto.store();

			this.konto = konto;

			String curr = konto.getWaehrung();
			if (curr == null || curr.length() == 0)
				konto.setWaehrung(HBCIProperties.CURRENCY_DEFAULT_DE);
			setJobParam("my",Converter.HibiscusKonto2HBCIKonto(konto));

			Date saldoDatum = konto.getSaldoDatum();
			Logger.info("SaldoDatum: " + saldoDatum);	
			if (saldoDatum != null)
			{
				// Mal schauen, ob wir ein konfiguriertes Offset haben
				int offset = res.getSettings().getInt("umsatz.startdate.offset", 0);
				if (offset != 0)
				{
					Logger.info("using custom offset for startdate: " + offset);
					Calendar cal = Calendar.getInstance();
					cal.setTime(saldoDatum);
					cal.add(Calendar.DATE, offset);
					saldoDatum = cal.getTime();
				}

				// checken, ob das Datum vielleicht in der Zukunft liegt. Das ist nicht zulaessig
				Date now = new Date();
				if (saldoDatum.after(now))
				{
					Logger.warn("future start date " + saldoDatum + " given. this is not allowed, changing to current date " + now);
					saldoDatum = now;
				}
				else
				{
					// andernfalls pruefen, ob das Datum innerhalb der von der Bank erlaubten Zeitspanne liegt
					int timeRange = KontoUtil.getUmsaetzeTimeRange(konto, true);
					if (timeRange > 0)
					{
						Calendar cal = Calendar.getInstance();
						cal.setTime(now);
						cal.add(Calendar.DATE, -timeRange);
						Date earliestDate = cal.getTime();
						if (saldoDatum.before(earliestDate))
						{
							Logger.warn("start date " + saldoDatum + " is more than " + timeRange + " days ago. this is not allowed, changing to earliest date " + earliestDate);
							saldoDatum = earliestDate;
						}
					}
				}

			} else {
				// Falls es noch keinen Saldo gibt, 10 Jahre zurück gehen. Banken liefern oft nur Daten der letzten 90 Tage, aber man kann es ja mal versuchen.
				Calendar cal = Calendar.getInstance();
				cal.add(Calendar.YEAR, -10);
				if (konto.getBLZ().equals("12030000")) {
					Logger.info("Sonderfall DKB: limitiere Abrufszeitraum auf 16 Tage");
					cal = Calendar.getInstance();
					cal.add(Calendar.DATE, -16);
				}
				saldoDatum = cal.getTime();
			}
			saldoDatum = DateUtil.startOfDay(saldoDatum);
			Logger.info("startdate: " + HBCI.LONGDATEFORMAT.format(saldoDatum));
			setJobParam("startdate", saldoDatum);
		}
		catch (RemoteException e)
		{
			throw e;
		}
		catch (ApplicationException e2)
		{
			throw e2;
		}
		catch (Throwable t)
		{
			Logger.error("error while executing job " + getIdentifier(),t);
			throw new ApplicationException(i18n.tr("Fehler beim Erstellen des Auftrags. Fehlermeldung: {0}",t.getMessage()),t);
		}
	}

	/**
	 * @see de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob#getIdentifier()
	 */
	public String getIdentifier() {
		return "WPDepotUms";
	}

	/**
	 * @see de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob#getName()
	 */
	public String getName() throws RemoteException
	{
		return "DepotUmsatzabruf " + konto.getLongName();
	}

	/**
	 * @see de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob#markExecuted()
	 */
	protected void markExecuted() throws RemoteException, ApplicationException
	{

		try {
			GVRWPDepotUms result =(GVRWPDepotUms) getJobResult();
			if (!result.isOK()) {
				throw new ApplicationException(result.getJobStatus().getErrorString());
			}
			if (Boolean.valueOf(konto.getMeta(PropHelper.DEBUGPROTOKOLL, "false"))) {
				HBCIDepotCsvDumper.dumpUmsaetze(result, konto);
			}
			parseDepotUmsatz(result, konto);

		} catch (Exception e) {
			throw new ApplicationException(e);
		}
	}

	protected void parseDepotUmsatz(GVRWPDepotUms ret, Konto konto) throws ApplicationException, RemoteException {
		List<Transaction> unbekannte = new ArrayList<Transaction>(); 
		for(Entry entry : ret.getEntries()) {
			for (FinancialInstrument i : entry.instruments) {
				for (Transaction t : i.transactions) {
					// Einlage Betrag = null; transaction_indicator: 2: Kapitalmassnahme; richtung: 2 Erhalt; bezahlung 2: frei
					// Auslieferung Betrag = null; transaction_indicator: 2: Corporate Action; richtung: 1 Lieferung; bezahlung 2: frei
					// Kauf Betrag = -9999, transaction_indicator: : 1: Settlement/Clearing; richtung: 2 Erhalt; bezahlung 2: frei
					// Verkauf Betrag = 9999, transaction_indicator :1: Settlement/Clearing; richtung 1: Lieferung bezahlung 2: frei
					if (t.storno) {
						de.willuhn.logging.Logger.error("Storno Buchung wird ignoriert und nicht berücksichtigt!\n"
								+ t.toString());
						continue;
					}
					if (t.bezahlung != Transaction.BEZAHLUNG_FREI
							|| t.anzahl.getType() != TypedValue.TYPE_STCK) {
						unbekannte.add(t);
						de.willuhn.logging.Logger.error("[1] Unbekannte Transaktion. Bitte nehmen sie Kontakt zum Author auf.\n"
								+ t.toString());
						continue;
					}
					String aktion = getAktion(konto, t);
					if (aktion == null) {
						continue;
					}
					if (aktion.length() == 0) {
						de.willuhn.logging.Logger.error("Unbekannte Transaktion. Bitte nehmen sie Kontakt zum Author auf.\n"
								+ t.toString());
						continue;
					}
					String orderid = i.wkn + i.isin + aktion + t.datum + t.anzahl + t.betrag; 
					try {
						String waehrung = "";
						BigDecimal gesamtbetrag = BigDecimal.ZERO;
						BigDecimal einzelbetrag = BigDecimal.ZERO;
						if (t.betrag != null) {
							gesamtbetrag = getGesamtbetrag(konto, aktion, t.betrag.getValue());
							waehrung = t.betrag.getCurr();
							// Scale 8 passend zur Spalte kurs decimal(20,8)
							einzelbetrag = gesamtbetrag.abs().divide(t.anzahl.getValue(), 8, RoundingMode.HALF_UP);
						}
						Umsatz u = Utils.addUmsatz(konto.getID(),
								Utils.getORcreateWKN(i.wkn, i.isin, i.name), aktion,
								i.toString() + "\n" + t.toString(),
								t.anzahl.getValue(),
								einzelbetrag, waehrung,
								gesamtbetrag, waehrung,
								t.datum,
								String.valueOf(orderid.hashCode()),
								"", BigDecimal.ZERO, "EUR", BigDecimal.ZERO, "EUR"
								);
						UmsatzHelper.storeUmsatzInHibiscus(u);
					} catch (RemoteException e) {
						e.printStackTrace();
						throw new ApplicationException(e);
					}
				}
			}
		}
		if (unbekannte.size() > 0) {
			Logger.warn("Unbekannte Transactionen");
			for (Transaction x : unbekannte) {
				Logger.warn(x.toString());
			}
			throw new ApplicationException("Es wurden Transactionen von einem unbekannten Typ gefunden.\nBitte kontaktieren sie den Autor (depotviewer@open4me.de) und senden sie ihm, falls es für sie akzeptabel ist, bitte das Logfiles (jameica.log) zu!");
		}
	}

	private String getAktion(Konto konto, Transaction t) throws RemoteException
	{
		if (isBLZ75090300(konto)) {
			return getAktionBLZ75090300(t);
		}
		if (isErtrag(t)) {
			Logger.info("Ertrag wird nicht als Depot-Order importiert.\n" + t.toString());
			return null;
		}
		if (t.transaction_indicator == Transaction.INDICATOR_CORPORATE_ACTION
				&& t.richtung == Transaction.RICHTUNG_ERHALT) {
			return DepotAktion.EINBUCHUNG.internal();
		} else if (t.transaction_indicator == Transaction.INDICATOR_CORPORATE_ACTION
				&& t.richtung == Transaction.RICHTUNG_LIEFERUNG) {
			return DepotAktion.AUSBUCHUNG.internal();
		} else if (t.transaction_indicator == Transaction.INDICATOR_SETTLEMENT_CLEARING
				&& t.richtung == Transaction.RICHTUNG_ERHALT) {
			return DepotAktion.KAUF.internal();
		} else if (t.transaction_indicator == Transaction.INDICATOR_SETTLEMENT_CLEARING
				&& t.richtung == Transaction.RICHTUNG_LIEFERUNG) {
			return DepotAktion.VERKAUF.internal();
		}
		return "";
	}

	private String getAktionBLZ75090300(Transaction t)
	{
		String freitext = t.freitext_details == null ? "" : t.freitext_details.trim();
		if ("Kauf".equalsIgnoreCase(freitext)) {
			return DepotAktion.KAUF.internal();
		}
		if ("Verkauf".equalsIgnoreCase(freitext)) {
			return DepotAktion.VERKAUF.internal();
		}
		if (isErtrag(t)) {
			Logger.info("BLZ 75090300: Ertrag wird nicht als Depot-Order importiert.\n" + t.toString());
			return null;
		}
		Logger.warn("BLZ 75090300: Depotumsatz wird nicht als Order importiert. Freitext: "
				+ freitext + "\n" + t.toString());
		return null;
	}

	/**
	 * Erträge liefert die Bank wie einen Kauf (Settlement/Clearing, Erhalt),
	 * sie sind aber keine Order.
	 */
	private boolean isErtrag(Transaction t)
	{
		String freitext = t.freitext_details == null ? "" : t.freitext_details.trim();
		return "Dividende".equalsIgnoreCase(freitext)
				|| "Ausschüttung".equalsIgnoreCase(freitext);
	}

	private BigDecimal getGesamtbetrag(Konto konto, String aktion, BigDecimal betrag) throws RemoteException
	{
		// Banken liefern unterschiedliche Vorzeichenkonventionen. Für erkannte
		// Käufe/Verkäufe gilt intern der Geldfluss aus Kundensicht.
		// Stornos werden bereits in parseDepotUmsatz ausgeschlossen.
		if (DepotAktion.KAUF.internal().equals(aktion)) {
			return betrag.abs().negate();
		}
		if (DepotAktion.VERKAUF.internal().equals(aktion)) {
			return betrag.abs();
		}
		return betrag;
	}

	private boolean isBLZ75090300(Konto konto) throws RemoteException
	{
		return "75090300".equals(konto.getBLZ());
	}

	@Override

	/**
	 * @see de.willuhn.jameica.hbci.server.hbci.AbstractHBCIJob#markFailed(java.lang.String)
	 */
	protected String markFailed(String error) throws RemoteException, ApplicationException
	{
		String msg = i18n.tr("Fehler beim Abrufen der Umsätze: {0}",error);
		konto.addToProtokoll(msg,Protokoll.TYP_ERROR);
		return msg;
	}

	@Override
	protected HibiscusDBObject getContext() {
		return null;
	}


}
