package com.liquilabs.vankoo.investment.acceptance;

import com.liquilabs.vankoo.investment.application.internal.commandservices.AuctionCommandServiceImpl;
import com.liquilabs.vankoo.investment.application.internal.outboundservices.acl.InvestorWalletService;
import com.liquilabs.vankoo.investment.domain.exceptions.InsufficientBalanceException;
import com.liquilabs.vankoo.investment.domain.model.aggregates.Auction;
import com.liquilabs.vankoo.investment.domain.model.commands.AddPartitionCommand;
import com.liquilabs.vankoo.investment.domain.model.entities.Partition;
import com.liquilabs.vankoo.investment.domain.model.valueobjects.*;
import com.liquilabs.vankoo.investment.domain.services.AuctionPricingCalculator;
import com.liquilabs.vankoo.investment.domain.services.AuctionPricingCalculatorTest;
import com.liquilabs.vankoo.investment.infrastructure.configuration.PricingProperties;
import com.liquilabs.vankoo.investment.infrastructure.persistence.jpa.repositories.AuctionRepository;
import io.cucumber.datatable.DataTable;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Steps de US09 (compra de fracciones) sobre el flujo real de compra:
 * {@link AuctionCommandServiceImpl#handle(AddPartitionCommand)} con el agregado {@link Auction}.
 * El repositorio es un mock que devuelve la subasta del escenario y la billetera es un fake en
 * memoria que se comporta como Finance: rechaza el débito sin saldo y no cobra dos veces la misma
 * transacción.
 *
 * <p>Los montos se leen con expresiones regulares: el feature está en español y Cucumber
 * leería «1000.00» con la coma como separador decimal.</p>
 */
public class SharePurchaseSteps {

    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    private static final Instant PUBLISHED_AT = Instant.parse("2026-09-07T17:00:00Z");
    private static final Instant NOW = PUBLISHED_AT.plus(Duration.ofHours(2));
    private static final LocalDate DUE_DATE = LocalDate.of(2026, 11, 6);
    private static final UserId INVESTOR = new UserId("investor-us09");
    private static final String AMOUNT = "(\\d+\\.\\d{2})";

    private final FakeWallet wallet = new FakeWallet();
    private Auction auction;
    private AuctionCommandServiceImpl commandService;
    private Partition partition;
    private RuntimeException rejection;
    private int partitionsBefore;

    @Given("que la operación tiene estos datos de fondeo:")
    public void auctionWithFunding(DataTable table) {
        Map<String, String> row = table.asMaps().getFirst();
        auction = new Auction(new InvoiceId("invoice-us09"), new UserId("mype-us09"),
                new Money(new BigDecimal("12000.00"), Currency.PEN), false,
                "20123456789", "Pagador S.A.", DUE_DATE);
        auction.evaluate("assessment-us09", ScoreGrade.B, true, PUBLISHED_AT);
        var calculation = new AuctionPricingCalculator().calculate(AuctionPricingCalculatorTest.pricingParameters(),
                auction.getFundableAmount(), ScoreGrade.B, LocalDate.of(2026, 9, 7), DUE_DATE);
        var quote = auction.createQuote(calculation, PUBLISHED_AT, Duration.ofHours(24));
        auction.acceptQuote(quote.getId(), PUBLISHED_AT, Duration.ofDays(7), Duration.ofDays(1), LIMA);

        // El monto objetivo sale de la cotización; el escenario fija el de la tabla para que las
        // cifras coincidan con el criterio de aceptación.
        Currency currency = Currency.valueOf(row.get("moneda"));
        ReflectionTestUtils.setField(auction, "targetAmount", money(row.get("monto objetivo"), currency));
        BigDecimal minimum = new BigDecimal(row.get("monto mínimo de inversión"));

        // Lo ya financiado es la participación real de otro inversionista.
        auction.addInvestment(new UserId("investor-previous"), money(row.get("monto financiado"), currency),
                minimum, "tx-previous", PUBLISHED_AT.plus(Duration.ofHours(1)));
        assertThat(auction.getStatus().name()).isEqualTo(row.get("estado"));

        AuctionRepository repository = mock(AuctionRepository.class);
        when(repository.findByIdForUpdate(auction.getId())).thenReturn(Optional.of(auction));
        when(repository.save(any(Auction.class))).thenAnswer(invocation -> invocation.getArgument(0));
        PricingProperties pricing = mock(PricingProperties.class);
        when(pricing.minimumFor(any(Currency.class))).thenReturn(minimum);
        commandService = new AuctionCommandServiceImpl(repository, new AuctionPricingCalculator(), pricing,
                Clock.fixed(NOW, ZoneOffset.UTC), wallet);
    }

    @Given("la ventana de fondeo sigue abierta")
    public void fundingWindowOpen() {
        assertThat(NOW).isBefore(auction.getExpiresAt());
    }

    @Given("^que el inversionista tiene un saldo de " + AMOUNT + " PEN en su billetera$")
    public void walletBalance(String balance) {
        wallet.balance = new BigDecimal(balance);
    }

    @Given("^ya confirmó una participación de " + AMOUNT + " PEN con la transacción \"([^\"]+)\"$")
    public void alreadyBought(String amount, String transactionId) {
        partition = buy(amount, Currency.PEN, transactionId);
        assertThat(rejection).isNull();
    }

    @When("^confirma una participación de " + AMOUNT + " (PEN|USD)$")
    public void buysShare(String amount, String currency) {
        partitionsBefore = auction.getPartitions().size();
        partition = buy(amount, Currency.valueOf(currency), "tx-us09");
    }

    @When("^repite la participación con la misma transacción \"([^\"]+)\"$")
    public void repeatsShare(String transactionId) {
        partitionsBefore = auction.getPartitions().size();
        Partition repeated = buy(partition.getAmount().amount().toPlainString(), Currency.PEN, transactionId);
        assertThat(repeated.getId()).isEqualTo(partition.getId());
    }

    @Then("el sistema registra la participación a nombre del inversionista")
    public void shareRegistered() {
        assertThat(rejection).isNull();
        assertThat(partition.getInvestorId()).isEqualTo(INVESTOR);
        assertThat(auction.getPartitions()).hasSize(partitionsBefore + 1).contains(partition);
    }

    @Then("^descuenta " + AMOUNT + " PEN de su billetera$")
    public void walletDebited(String amount) {
        assertThat(wallet.debited).isEqualByComparingTo(amount);
    }

    @Then("la operación queda con este avance:")
    public void fundingProgress(DataTable table) {
        Map<String, String> row = table.asMaps().getFirst();
        BigDecimal target = auction.getTargetAmount().amount();
        BigDecimal funded = auction.getCurrentFunding().amount();
        BigDecimal progress = funded.multiply(new BigDecimal("100")).divide(target, 0, RoundingMode.HALF_UP);
        assertThat(funded).isEqualByComparingTo(row.get("monto financiado"));
        assertThat(target.subtract(funded)).isEqualByComparingTo(row.get("saldo pendiente"));
        assertThat(progress + " %").isEqualTo(row.get("avance"));
    }

    @Then("la operación cambia su estado a {string}")
    public void auctionStatus(String status) {
        assertThat(rejection).isNull();
        assertThat(auction.getStatus()).isEqualTo(AuctionStatus.valueOf(status));
    }

    @Then("el sistema rechaza la participación por {string}")
    public void shareRejected(String reason) {
        assertThat(rejection).as("la compra debía rechazarse").isNotNull();
        switch (reason) {
            case "saldo insuficiente" -> assertThat(rejection).isInstanceOf(InsufficientBalanceException.class);
            case "el monto supera el saldo pendiente" -> assertThat(rejection).hasMessageContaining("exceeds the remaining");
            case "el monto es menor que el mínimo" -> assertThat(rejection).hasMessageContaining("below the minimum");
            case "la moneda no coincide con la subasta" -> assertThat(rejection).hasMessageContaining("currency must match");
            default -> throw new IllegalArgumentException("Motivo desconocido: " + reason);
        }
        assertThat(auction.getPartitions()).hasSize(partitionsBefore);
    }

    @Then("^el saldo de la billetera sigue siendo " + AMOUNT + " PEN$")
    public void walletUnchanged(String balance) {
        assertThat(wallet.balance).isEqualByComparingTo(balance);
    }

    @Then("^el monto financiado sigue siendo " + AMOUNT + " PEN$")
    public void fundingUnchanged(String funded) {
        assertThat(auction.getCurrentFunding().amount()).isEqualByComparingTo(funded);
    }

    @Then("el sistema no registra una segunda participación")
    public void noSecondShare() {
        assertThat(auction.getPartitions()).hasSize(partitionsBefore);
        assertThat(wallet.debits).isEqualTo(1);
    }

    private Partition buy(String amount, Currency currency, String transactionId) {
        rejection = null;
        try {
            return commandService.handle(new AddPartitionCommand(auction.getId(), INVESTOR,
                    money(amount, currency), transactionId));
        } catch (RuntimeException e) {
            rejection = e;
            return null;
        }
    }

    private static Money money(String amount, Currency currency) {
        return new Money(new BigDecimal(amount), currency);
    }

    /** Billetera del inversionista como la expone Finance: sin saldo rechaza, y cada transacción se cobra una vez. */
    private static final class FakeWallet implements InvestorWalletService {
        private BigDecimal balance = BigDecimal.ZERO;
        private BigDecimal debited = BigDecimal.ZERO;
        private int debits;
        private final Set<String> paidTransactions = new HashSet<>();

        @Override
        public void debitForInvestment(UserId investorId, Money amount, String idempotencyKey) {
            if (!paidTransactions.add(idempotencyKey)) {
                return;
            }
            if (balance.compareTo(amount.amount()) < 0) {
                paidTransactions.remove(idempotencyKey);
                throw new InsufficientBalanceException("The wallet's balance does not cover this investment");
            }
            balance = balance.subtract(amount.amount());
            debited = debited.add(amount.amount());
            debits++;
        }
    }
}
